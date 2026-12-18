# Google Workspace governance (`GOOGLE_WORKSPACE`)

A PF4J plugin exposing **up to fourteen curated tools** (only those of the services you enable): ten read-only tools and four write tools, the creation of a Gmail draft (never sent), of a Calendar event (inviting only allowed domains), the upload of a Drive file and the update of the Drive files the same integration uploaded. It is not a general Google proxy. No OpenAPI document, origin, method, request body, headers, token endpoint, fields mask or pagination cursor can be supplied by an agent. Empty policy denies all objects; invalid configuration exposes no tools and is reported as a load failure of the integration. The server log names the refusal code and the path of the offending field, built from schema keys and array indexes only (e.g. `INVALID_INPUT at calendar.allowedCalendarIds[0]`), never a configuration value. `INVALID_INPUT` on an ID path means that value is not a bare ID (`[A-Za-z0-9_@.+-]`, 1–254 chars, not `primary`/`me`); `INVALID_CONFIG` means a structural problem (unknown key, wrong type, limit out of range, duplicate, allow/block overlap, an enabled service with nothing listed to read).

See [google-workspace-setup.md](google-workspace-setup.md) for the step-by-step setup in the Google Cloud console, the Google Admin console and AgentOS, the security questions and the revocation procedures.

## Tool catalog

Tools are named `<configName>__<suffix>`; configuration names must match `[A-Za-z0-9_-]{1,36}` without `__`.

| Suffix | Arguments | Capability |
|---|---|---|
| `drive_list` | optional `query` (name contains), `fullText` (content contains), `mimeType` (exact type), `folderId` (one allowed folder) | List allowed files: id, name, MIME type, size, modifiedTime, webViewLink |
| `drive_metadata` | `fileId` | Verify object membership, return the same projected metadata |
| `drive_read` | `fileId`, optional `format` | Read **any** allowed file, see [Reading Drive files](#reading-drive-files) |
| `calendar_events` | `calendarId`, `timeMin`, `timeMax` | Read events in an explicit RFC3339 window of at most 31 days |
| `calendar_event` | `calendarId`, `eventId` | Read an event on an explicitly allowed calendar |
| `gmail_search` | optional `query` | Gmail search of the mailbox, received and sent mails (`in:sent`), narrowed by the required labels when listed (live labels rechecked) |
| `gmail_metadata` | `messageId` | Selected message ID and Subject/From/To/Date headers |
| `gmail_read` | `messageId` | Selected message's inline single-part `text/plain` body only |
| `gmail_draft_list` | optional `query` | List the drafts of the mailbox: draft ID and Subject/From/To/Date headers, narrowed by the required labels when listed |
| `gmail_draft_read` | `draftId` | Selected draft's headers and text (same body rules as `gmail_read`); read-only, the draft is neither changed nor sent |
| `gmail_draft_create` | `to`, optional `cc`, `subject`, `body` | Create a plain-text draft, **never sent** (service `GMAIL_DRAFTS`, see [Write services](#write-services)) |
| `calendar_event_create` | `calendarId`, `summary`, `start`, `end`, optional `description`, `location`, `timeZone`, `attendees` | Create one event inviting only allowed domains (service `CALENDAR_WRITE`) |
| `drive_upload` | `name`, `source` (case exchange path) or `content` (text), optional `mimeType`, `folderId` or `driveId` | Upload a new file to a writable drive (service `DRIVE_WRITE`, see [Drive uploads](#drive-uploads-drivewrite-scope-drivefile)) |
| `drive_update` | `fileId`, `source` or `content`, optional `name` | Replace the content of a file **this integration uploaded** (service `DRIVE_WRITE`) |

Calendar returns only event id, summary, description, location, status and projected start/end date/time/timezone. Attendees, organizer, attachments, conference links and raw calendar response data are excluded. Drive list never returns parents, permissions, owners, shortcut target IDs or raw Drive data; `webViewLink` is the link a user opens with their own Google rights, it grants nothing. Gmail never returns snippets, thread IDs, arbitrary headers, counts or unrelated label IDs.

Unsupported: writes other than the creations and the Drive update below (no send, delete, move, copy, permission change, conversion to a Google type...), permissions, shared-drive enumeration, changes/history feeds, recursive folder traversal, a raw Drive `q` query, shortcuts to shortcuts, exports of Forms/Sites/Maps, Calendar ACL/free-busy/calendar-list, Gmail threads, attachments, updating/sending drafts, send, settings, and (on REST) multipart/HTML/raw Gmail bodies (see [MCP servers](#mcp-servers-service-endpoints) for the MCP difference). An argument a tool does not declare (`method`, `path`, `fields`, `pageToken`, `body` on a read tool...) is refused `UNSUPPORTED`.

## Reading Drive files

`drive_read` takes any file the policy allows and decides from its live `mimeType` how to hand it over. The policy is about **which** files, never about their format.

| File | Request to Google | Default format | Other formats (`format`) |
|---|---|---|---|
| Google Doc | `export` | `text/markdown` | `text/plain`, `text/html`, `application/pdf`, docx, rtf, odt, epub |
| Google Sheet | `export` | `text/csv` (first sheet only) | `text/tab-separated-values`, `application/pdf`, xlsx (every sheet), ods |
| Google Slides | `export` | `text/plain` | `application/pdf`, pptx, odp |
| Google Drawing | `export` | `image/png` | `image/jpeg`, `image/svg+xml`, `application/pdf` |
| Apps Script | `export` | script JSON | |
| Other Google types (Forms, Sites, Maps), folders | none | `UNSUPPORTED` with the reason | |
| Any other file (text, PDF, Office, images, zip...) | `alt=media` | as it is | `format` is refused |
| Shortcut | as for its target, once the target passes the policy | | |

The answer is text **inline** when the content is textual (the rule of the HTTP plugin: `text/*`, `+json`, `+xml`, `+yaml`, JSON, XML, YAML, JavaScript) and fits `maxOutputChars`. Otherwise:

- with `drive.downloadDirectory` set to `{{CASE_EXCHANGE}}`, the file is written to `google-drive/<fileId>-<name>.<ext>` in the case exchange and the answer gives `savedTo`, `bytes` and the MIME type. The agent opens it with its case exchange file tools: `readDocument` (docx), `readAsImage` (pdf, pptx, images), `readSpreadsheet` (xlsx), `readFile` (text). The name keeps only letters, digits, `_ . -` and spaces, never starts with a dot and is written atomically, so it cannot leave the folder;
- without it, long text is returned **truncated with a marker** (`[truncated: showing X of Y chars ...]`) and a binary file is refused `UNSUPPORTED` with the setting to change, **before** its content is fetched.

`drive.downloadDirectory` must be exactly `{{CASE_EXCHANGE}}`: the service resolves it per run with its own permission rules (`ExchangePathRunIntegration`), and drops the integration from a run where it cannot. A fixed path and `{{NAMESPACE_EXCHANGE}}` are refused at save: a downloaded document stays in the case and is never published to every member of the namespace. Content is fetched with `Accept: */*`, a 120-second timeout and a cap of `drive.maxDownloadBytes` (20 MB by default, 1 MB to 50 MB; Google itself exports at most 10 MB). A file over the cap is refused `LIMIT_EXCEEDED`, never cut.

The policy facts of the file (and of a shortcut's target) are fetched again after the content: if they changed or no longer pass, the content is neither returned nor written. Truncating the content of **one** allowed file is not a partial authorization claim; lists keep their all-or-nothing rule below.

## Write services

Three services write (Gmail drafts, Calendar events, Drive uploads), each with its own section, its own Enabled box (off by default) and its own scope in the connection policy. They are services of their own so that **a read-only Auth Setting never receives them**: the host offers a service only when the bound setting requests all of its scopes. Use a separate Auth Setting (for example `GOOGLE_COMPOSE`) and a separate integration of type `GOOGLE_WORKSPACE` (for example `GOOGLE_WORKSPACE_COMPOSE`) for writes; the existing read-only integration does not change.

The REST transport has a fixed route set per method. A JSON POST exists for exactly `POST /gmail/v1/users/me/drafts` and `POST /calendar/v3/calendars/{id}/events`; the two Drive upload routes are described in [Drive uploads](#drive-uploads-drivewrite-scope-drivefile). On MCP, the closed tool lists of `McpClient` play the same role. There is no route to send mail (`drafts.send`, `messages.send`), to update, patch, import or delete, so no argument can reach them. The plugin builds every byte it sends; a write is sent once (no retry, no redirect), after every check passed.

### Gmail drafts (`gmailDrafts`, scope `gmail.compose`)

- `to` and `cc` are comma-separated plain addresses (`local@domain`, at most 50 in all). Display names, angle brackets, quotes and comments are refused rather than parsed. No `bcc`, attachment, HTML, thread reply or update.
- The plugin writes the MIME message itself: `To`, `Cc`, `Subject` (RFC 2047 encoded when not ASCII), `MIME-Version`, `Content-Type: text/plain; charset=UTF-8`, `Content-Transfer-Encoding: base64`, then the body in base64. Line breaks are refused in every argument but the body, and the body is encoded, so no argument can add a header.
- The answer gives `draftId` and `sent: false`. **A person sends the draft from Gmail**: that click is the human check.
- `gmailDrafts.connectedAccountDomains` (optional): when listed, the address of the connected account is read (`users/me/profile`) before the creation and must be in one of these domains. Empty: any connected account, a personal one included (useful to test).

### Calendar events (`calendarWrite`, scope `calendar.events`)

- `calendarId` must be `primary` with `calendarWrite.allowMyCalendar`, or one of `calendarWrite.writableCalendarIds`. Reading a calendar (`calendar.allowedCalendarIds`) never grants writing to it.
- `calendarWrite.allowedAttendeeDomains` is **required**. Every attendee (comma-separated, at most 100) must have exactly one of these domains, lower-cased: a subdomain, a look-alike (`whoz.com.evil.io`) or an address without a domain is refused before anything is sent. The refusal does not echo the address.
- Imposed by the plugin, never chosen by the agent: `guestsCanInviteOthers=false`, `guestsCanModify=false`, default reminders, `sendUpdates=all` (`none` without attendees). Conference data, attachments, visibility, organizer and extended properties are never sent. No update or delete.
- `start` and `end` are both RFC3339 date-times with an offset, or both dates (all-day event); the event lasts at most 31 days. `timeZone` is an optional IANA name.
- `calendarWrite.connectedAccountDomains` (optional): when listed, the owner of the connected account's primary calendar (the `summary` of its event list, readable with `calendar.events`) must be in one of these domains.
- **Groups:** an address of a group of an allowed domain passes, and Google invites every member of the group, external members included. Govern group membership in the Workspace admin console.

Domains in these lists are bare lower-case DNS names of at least two labels (`example.com`), compared exactly, without wildcard; at most 50 per list. They are set by the administrator and never compared with the AgentOS user.

### Drive uploads (`driveWrite`, scope `drive.file`)

The goal: some drives read-only, others where the agent also uploads files and then edits **the files it uploaded**, never a file written by a person. Bind an Auth Setting that requests `drive.readonly` **and** `drive.file` (for example `GOOGLE_DRIVE_RW`); `drive.readonly` reads, governed by the Drive section as before, `drive.file` writes.

- **The agent writes only where it may read.** `driveWrite` needs `drive.enabled`; `driveWrite.writableSharedDriveIds` must be a subset of `drive.allowedSharedDriveIds` (the other allowed drives stay read-only); `driveWrite.allowMyDrive` (default false) needs `drive.allowMyDrive`. Saving anything else is refused, naming the field.
- `drive_upload` creates a file in a folder of a writable drive (`folderId`, checked against the read policy first), at the root of a writable shared drive (`driveId`), at the root of My Drive when allowed, or in the only writable shared drive when there is one. The content is a file of the case exchange (`source`, a relative path: normalized, links resolved, it must stay in the exchange; hidden segments such as `.env` are refused, and so is every sensitive file of the SDK list `SensitiveFileDetector` (the one the file tools refuse to read: `*.key`, `*.pem`, `*.p12`, `*.pfx`, `id_rsa` and the other SSH keys, `credentials.json`, `token.json`...), on any segment of the path and on the name a link resolves to; needs `drive.downloadDirectory` set to `{{CASE_EXCHANGE}}`) or text (`content`). The file is stored as it is, never converted to a Google type. At most `driveWrite.maxUploadBytes` (5 MB by default and at most, 1 MB minimum): one `multipart` upload.
- `drive_update` replaces the content of one file (a new revision, Google keeps the history) and optionally renames it. Its type, parents, sharing and properties never change. It is refused, before anything is sent, unless the live file passes the read policy, sits in a writable drive, is not a folder, shortcut or Google type, Google reports `isAppAuthorized: true`, and its `appProperties` carry `agentosCreated=true` and `agentosIntegration=<namespaceId>/<integration name>`, set by `drive_upload`. `appProperties` are private to the OAuth application: a person cannot set them from the Drive UI.
- **Two barriers.** Google itself, with `drive.file`, lets the application change only the files it created (or a user opened with it). The mark narrows that to the integration: the OAuth client is shared by every integration and user of the platform.
- **Deleting and recreating an integration.** The mark holds the namespace and the name of the integration, not its ID: an integration deleted and created again **under the same name, in the same namespace**, keeps editing the files uploaded before, as long as the Auth Setting uses the same OAuth client and the user has not revoked the application in their Google account. A renamed integration, another namespace, another OAuth client or a revoked access no longer edits them; they stay readable.
- `drive_list` and `drive_metadata` add `editable: true` to the files `drive_update` accepts. `isAppAuthorized` and `appProperties` are never returned.
- The transport has exactly two Drive write routes: `POST /upload/drive/v3/files` and `PATCH /upload/drive/v3/files/{id}`, with `uploadType=multipart` and only `supportsAllDrives` and `fields` besides, so `addParents`/`removeParents` (a move) cannot be sent. No `DELETE`, copy, permissions or resumable upload route exists. The multipart body is built by the plugin, its random boundary checked against the content.
- The audit (`connection.tool.call`) records `createdId` or `updatedId` and `driveId` (`my-drive` for My Drive), never the name or the content.

`drive.file` is a non-sensitive scope at Google: no app verification is needed for it. It still lets any holder of the token create files in the user's Drive: see [Bypass limits](#bypass-limits).

Each write is audited by the host (`connection.tool.call`) with, besides the usual fields, `createdId` (or `updatedId` for a Drive update), `driveId` for a Drive write, `recipientDomains` (the domains reached, never the addresses) and `connectedAccountDomain` when it was checked. The host reads them from the tool result metadata through an allowlist of these five keys.

## Save-time validation

The service validates a `GOOGLE_WORKSPACE` configuration when it is created or updated (`PluginConfigValidationPolicy`), by asking the plugin to build its tools from the saved parameters, without network or credentials. An invalid configuration is refused with HTTP 422 and the integration form shows the reason, e.g. `INVALID_CONFIG at drive.blockedSharedDriveIds: a shared drive ID cannot be both allowed and blocked`. The rules stay owned by the plugin. Each row is validated alone: a namespace row that is valid alone but conflicts once merged with the platform row is still reported at run time as a load failure.

## Services are opt-in, and the platform decides what exists

Drive, Calendar and Gmail each have an **Enabled** checkbox (`drive.enabled`, `calendar.enabled`, `gmail.enabled`), off by default. A service that is not enabled has **no tool at all**, whatever else its section says. An enabled service is still denied everything until its section lists what may be read: at least one shared drive or `allowMyDrive` for Drive, `allowMyCalendar` or one other calendar for Calendar. Gmail needs nothing more: enabled, it reads the mailbox of the connected account, narrowed by `requiredLabelIds` when listed. Saving a configuration that enables a service with nothing to read is refused, naming the field.

The plugin holds no Google URL or origin, and grants no scope. They come from the server connection policy (`agentos.connections.policies.<id>.service-scopes` and `resource-origins`, see [connection-policies.md](connection-policies.md)), which the host hands to the plugin through the connection capability. The plugin only **declares** the scope each service needs (`requiredServiceScopes()`), so that the host checks at startup that its policy and the plugin agree: a service name the policy lists but the plugin does not know, or a needed scope the policy does not allow, fails the startup. An enabled service fails the load (`SERVICE_UNAVAILABLE`) unless the policy offers it to the bound Auth Setting, that is, unless the setting requests all the scopes the policy lists for that service. No policy, or not exactly one resource origin, fails the load (`POLICY_MISSING`); there is no built-in fallback. To keep a service off at Google's side as well, leave its scope out of the bound Auth Setting.

## Policy semantics

- `drive.allowedSharedDriveIds` is a positive membership allowlist; every returned object must carry an allowed `driveId`. `blockedSharedDriveIds` explicitly denies membership. Overlapping allow/block sets are invalid rather than ambiguous. IDs are not path prefixes. A list asks Google **for each allowed shared drive explicitly** (`corpora=drive&driveId=<id>`), because the user corpus does not reliably return shared drive files, and asks for My Drive (`corpora=user`, without shared drives) only when `allowMyDrive` is set. Blocked or unlisted drives are never queried. Each of these queries has its own page budget (`maxPages`); the item budget (`maxItems`) is shared by all of them.
- `drive.allowMyDrive` defaults to false. When true, only objects with no `driveId` **and `ownedByMe: true`** pass. This intentionally excludes files shared from another person's My Drive, including files placed in shared folders. It is ownership scope, not folder-path scope.
- Shortcut metadata and reads require both shortcut and target to be governed, with a freshly fetched target; a read returns the target's content. Denied targets are filtered from lists and refuse direct reads. Recursive shortcuts are unsupported.
- `folderId` lists one folder: the folder is fetched and must pass the policy **before** any list query, and only its own drive is then asked, so browsing never leaves the allowed perimeter. `mimeType` must be a bare MIME type; `query` and `fullText` are quoted and escaped by the plugin. Target lookup errors/missing policy facts fail the entire list rather than implying denial was fully checked.
- `calendar.allowMyCalendar` (default false) lets the agent read the main calendar of the Google account that connects, so each user reads their own: the agent names it `primary`, Google's alias, which is accepted only when this box is ticked, and ticking it opens no other calendar. `calendar.allowedCalendarIds` names the exact IDs of other calendars (a shared team calendar, for instance); the aliases `primary` and `me` are refused there. IDs are verified before event requests; direct event reads verify the returned event ID. No cross-calendar links are followed.
- Gmail, once enabled, reads the **whole mailbox** of the Google account that connects. `gmail.requiredLabelIds` is an optional narrowing: when listed, a message is readable only if it carries **all** of them, checked on the live message at every access (on REST a search is narrowed by the first label at Google's side; the Gmail MCP server has no label filter, so every candidate is checked by the plugin and counts in `maxItems`). All calls use `users/me`; the agent cannot select another account. Sent mails are messages of the mailbox like the others (`gmail_search` with `in:sent`); drafts are a resource of their own, listed and read by `gmail_draft_list` and `gmail_draft_read` (Gmail `drafts.list`/`drafts.get`, or the MCP tools `list_drafts`/`get_draft`, both within `gmail.readonly`), under the same rule: a draft is readable only if its message carries every required label. On the shipped MCP route (`/mcp/v1self`), "whole mailbox" means what Google lets an agent read without a person's approval: with the default rules of the Google Admin console, a search leaves out the mails exchanged with accounts outside the organization, without saying so (see [Approvals: `/mcp/v1` and `/mcp/v1self`](#approvals-mcpv1-and-mcpv1self)).
- **Labels are a filter, not a confidentiality boundary.** Anyone with access to the mailbox, and any Gmail filter, can add a label to a message and thereby make it readable by the agent. Without labels, enable Gmail only for agents and users that may read every email of the connected account, and leave the Gmail scope out of the Auth Setting otherwise. No thread expansion.
- Drive content and Gmail text reads re-fetch policy facts after fetching content and discard output if metadata changes or selection no longer passes. This reduces races but is not a Google-side transactional snapshot: a move away and back between checks cannot be detected. Administrator-enforced Google ACLs, account separation and read-only OAuth grants remain necessary.
- Configuration is copied into immutable sets when tools are constructed and revalidated at every execution. A mutable source JsonNode cannot widen a running tool. A configuration change applies when tools are resolved for a new run; it does not revoke an already-resolved run mid-turn. Stop active runs for immediate revocation.

## Bounds and fail-closed behavior

Calendar event windows must be positive and no longer than exactly `Duration.ofDays(31)` (744 hours). A window exceeding the limit by one nanosecond is refused before any event request; timezone offsets are compared as instants, without day truncation.

`maxPages` defaults to 3 (1–10), `maxItems` to 100 (1–100), `maxOutputChars` to 16384 (1024–65536), `drive.maxDownloadBytes` to 20971520 (1 MB–50 MB). Metadata bodies are capped at 262144 bytes and must be JSON; file content is capped at `drive.maxDownloadBytes` (see [Reading Drive files](#reading-drive-files)). A list or metadata answer over a bound is refused, never truncated into a partial authorization claim.

Lists consume pagination internally and buffer only within item/page budgets. No raw cursors, total counts, result-size estimates, links or denied entries are returned. A remaining page after the budget, repeated/malformed cursor, malformed entry, `incompleteSearch`, truncated body, or failed later request discards **all** earlier results. `maxItems` counts the items a list would **return**: a Drive file the policy hides (a file shared into My Drive, a blocked drive) does not use the budget, and My Drive is asked for the files I own only (`'me' in owners`). Gmail and Calendar candidates all count. Narrow searches if a list hits a limit. The error/latency can still reveal that a request hit a limit or failed; this is not a noninterference system.

Only stable refusal codes are emitted: `POLICY_DENIED`, `INVALID_CONFIG`, `INVALID_INPUT`, `UNSUPPORTED`, `AUTH_MISSING`, `LIMIT_EXCEEDED`, `NOT_FOUND`, `UPSTREAM_ERROR`, and `APPROVAL_REQUIRED` on MCP (see [MCP servers](#mcp-servers-service-endpoints)). Loading an integration may also fail with `POLICY_MISSING` or `SERVICE_UNAVAILABLE` (see [Services are opt-in](#services-are-opt-in-and-the-platform-decides-what-exists)). A call the host connection policy refuses (a setting changed since the tools were resolved, a destination outside the policy...) answers `CONNECTION_POLICY_DENIED` followed by the rule that refused, never a value (see [connection-policies.md](connection-policies.md#refusals)). When Google refuses a request, the code is followed by the bare HTTP status, for example `UPSTREAM_ERROR (HTTP 403)`, so an administrator can tell a missing scope or a disabled API (403), a bad request (400) and a rate limit (429) apart; never the body, URL or headers. A shortcut whose target is gone (`NOT_FOUND`) is left out of a list instead of failing it. Raw upstream errors, locations, URLs, credentials and exception text are not returned or logged by this plugin. This intentionally sacrifices detailed Google diagnostics. Credential secrets (access token, refresh token) are checked against successful outputs to prevent accidental echoes; the other fields of the credential (`tokenType`, scopes, expiry) are not, so a document containing the word `Bearer` stays readable. Transformed/encoded secrets are not claimed to be universally detectable.

## Native authentication and origins

Bind `authSettingName` to a native **`OAUTH_REGISTERED`** Auth Setting whose endpoints, scopes and the integration type are inside a server connection policy:

- authorization and token URLs exactly those the policy lists (for Google, `https://accounts.google.com/o/oauth2/v2/auth` and `https://oauth2.googleapis.com/token`);
- nonempty scopes, all of them listed by the policy (its `service-scopes`).

The shipped `google-workspace` policy in `application.yml` declares `DRIVE`, `CALENDAR` and `GMAIL` with their read-only scopes, `GMAIL_DRAFTS` (`gmail.compose`), `CALENDAR_WRITE` (`calendar.events`) and `DRIVE_WRITE` (`drive.file`), and the single origin `https://www.googleapis.com`. An Auth Setting requesting only the read-only scopes is offered only the read services. Changing a scope or an origin is a configuration change, not a release.

With an **External** OAuth application, `drive.readonly`, `gmail.readonly` and `gmail.compose` are restricted scopes, `calendar.readonly` and `calendar.events` sensitive ones, and `drive.file` a non-sensitive one at Google: add them to the consent screen and to the verification request, or mark the OAuth client as trusted in the Workspace admin console (accounts of that domain only). An **Internal** application (users of the organization only) needs no verification. Avoid the Testing publishing status: its refresh tokens expire after 7 days.

Actual scope evidence in the native credential's `scope` field must be nonempty and within the setting's requested scopes and the policy's allowed scopes; the plugin additionally requires, on every call, that the grant covers the scopes of the service being called and contains nothing outside what the policy currently offers. The service rejects broad, unknown, blank or missing saved grant evidence **before refresh**, including when the setting was narrowed after consent; it does not silently refresh a rejected grant. Reconnect/reconsent with least privilege (revoke the old provider grant if necessary). Editing requested scopes does not downgrade a saved Google grant.

For governed runs only, a successful refresh of the exact native row's refresh token may preserve that row's previously validated granted scope when the response **omits** scope. This is evidence from the same user/setting/refresh grant, not an inference from requested configuration. Explicit blank, null, unknown or broad replacement scopes are rejected before storing or returning the refreshed credential. New authorization requires actual scope evidence; no original-grant evidence is invented. Generic OAuth integrations not bound to governance retain their existing behavior. The plugin independently revalidates approved actual scope evidence on every invocation before resource transport.

Use the narrowest subset needed. Registered OAuth uses AgentOS's native encrypted per-user credential lifecycle, PKCE, offline authorization and refresh; no client secret belongs in integration parameters. Discovery/custom/static credentials are refused for governed integrations by the service **before** invoking the native supplier (checking after refresh would be too late). Google token requests do not follow redirects or retry. A shared Auth Setting bound to Google governance is constrained for the entire run, including other integrations using that same setting.

Tools require a native user UUID, OAuth token whose `Credential.userId` matches that user, and the same user/namespace as tool resolution. The captured integration-specific supplier is used rather than a possibly different invocation supplier. No anonymous or static-token fallback. Account-to-native-user identity is a trusted native OAuth binding. Drive, Calendar and Gmail do not independently equate the native identity email to the Google account email.

Resource requests use only the single origin the connection policy lists (`https://www.googleapis.com:443` in the shipped policy), GET on the built-in read route set, POST on the two JSON write routes and the Drive upload, PATCH on the Drive update only, and encoded path/query values. The Google plugin creates its **own strict `HttpClientHolder(OutboundUrlPolicy())`**; the HTTP plugin's permissive startup/environment flag never relaxes Google policy. No redirects or connection retries, 20-second call timeout for metadata and 120 seconds for file content, public-address DNS policy and JVM TLS/proxy configuration.

## MCP servers (`service-endpoints`)

| Service | Shipped route | Why |
|---|---|---|
| `DRIVE` (reads) | MCP | |
| `CALENDAR` (reads) | MCP | |
| `GMAIL` (reads) | MCP | |
| `GMAIL_DRAFTS` | MCP, plus the REST profile `users/me/profile` when `gmailDrafts.connectedAccountDomains` is listed | the MCP servers give the address only through the People server and its extra scopes |
| `CALENDAR_WRITE` | REST | the Calendar MCP server asks a person to approve `create_event` (MCP `-32021`) unless the Admin console allows it, see below |
| `DRIVE_WRITE` | REST, always | the Drive MCP server gives no application properties: it cannot tell which files an integration uploaded |

A service whose endpoint the connection policy lists in `service-endpoints` is called through the Google Workspace MCP server of that service instead of the REST API. The tools, their arguments, the configuration, the refusal codes and the audit do not change: the policy of each service runs over a gateway (`drive/`, `gmail/`, `calendar/`), with a REST and an MCP implementation, and the protocol stops at the gateway.

- Use the `/mcp/v1self` endpoints (see [Approvals: `/mcp/v1` and `/mcp/v1self`](#approvals-mcpv1-and-mcpv1self) for what they leave out and how to change it). The plugin does not implement form elicitation: a call for which Google asks a person to approve is refused `APPROVAL_REQUIRED` (whether Google says so in a result, `input_required`, or as the MCP error `-32021` MissingRequiredClientCapability, which comes with HTTP 400), and lists leave out what would need an approval (by default, data owned or shared by accounts outside the organization). An administrator can allow "External data access" in the Google Admin console (Agents > User review for external agents).
- `McpClient` calls only a closed list of tools per service (Drive: `search_files`, `get_file_metadata`, `download_file_content`; Calendar: `list_events`, `get_event`, and `create_event` plus `list_events` (owner of the primary calendar) for writes; Gmail: `search_threads`, `get_thread`, `get_message`, `list_drafts`, `get_draft`, and `create_draft` for drafts). The People server is not called. Sending, forwarding, replying, sharing, trashing, updating and every other tool of these servers are refused before anything is sent.
- One JSON-RPC `tools/call` per POST, stateless, JSON or event-stream answers, bounded bodies, the strict client of the REST transport. A JSON-RPC error is `UPSTREAM_ERROR (MCP code)`, a tool error `NOT_FOUND` or `UPSTREAM_ERROR`, never the text of Google.
- Known differences with REST, kept as declared divergences in the contract specs: `gmail_read` returns the text Google gives for HTML messages (attachments stay out); `gmail_search` has no label filter at Google's side (see Policy semantics); dates of mails are RFC 3339 instants; file content arrives in base64 and `drive.maxDownloadBytes` applies to the decoded bytes; ownership of a My Drive file is the owner of the root of My Drive.
- **Drive uploads stay on REST.** The Drive MCP server gives no application properties, so it cannot tell which files an integration uploaded: `drive_upload` and `drive_update` keep the REST routes, and with Drive on MCP, reads no longer mark files `editable`.
- `gmailDrafts.connectedAccountDomains` reads the address of the connected account from the Gmail REST profile (`users/me/profile`, readable with `gmail.compose`), even when drafts are created through MCP: the MCP servers give it only through the People server, which needs more scopes.
- `calendar_event_create` on MCP sends the local time in the zone of `timeZone`, without offset (the server refuses an offset with a time zone), or the date-time with its offset when no zone is given.
- A refusal of an MCP server names the tool refused and, for a refused token, the OAuth error and the scopes Google names: `UPSTREAM_ERROR (create_event: HTTP 403, insufficient_scope, needs ...)`; for a refused request (HTTP 400), the error status and the names of the fields Google refuses (`INVALID_ARGUMENT, fields startTime`), or the JSON-RPC code when the MCP server refuses the message itself (`create_event: HTTP 400, MCP -32602`, arguments outside the schema of the tool). Never the message of Google.
- Google requires MCP traffic to be screened against prompt injection (Model Armor, or a documented solution of your own). This is a deployment decision, outside the plugin.

The shipped policy calls every service through MCP but `DRIVE_WRITE`, which has no MCP route, and `CALENDAR_WRITE`, kept on REST for now: the Calendar MCP server asks a person to approve `create_event` (`APPROVAL_REQUIRED`, MCP `-32021`) unless an administrator sets **Internal collaboration** to **Allow** in the Google Admin console (Agents > Agent access management > User review for external agents), a setting that applies to every external agent of the users it targets. Adding `CALENDAR_WRITE: "https://calendarmcp.googleapis.com/mcp/v1self"` to `service-endpoints` moves it to MCP once that is decided. Removing a line from `service-endpoints` brings a service back to REST, without a release.

**Before enabling an endpoint**, in the Google Cloud project of the OAuth client: enable the MCP service (`drivemcp.googleapis.com`, `calendarmcp.googleapis.com`, `gmailmcp.googleapis.com`), and tick **Use this client for an AI-powered agent** on the client (Google Auth Platform > Clients). Without that box, the MCP servers refuse the token with `UPSTREAM_ERROR (HTTP 401)` while the REST APIs still accept it. Reconnect the account in AgentOS after changing the client, so the token is issued anew.

### Approvals: `/mcp/v1` and `/mcp/v1self`

Each Google Workspace MCP server has two endpoints. They take the same OAuth token and the same scopes: neither grants more rights than the other. They differ only in what happens when Google wants a person to approve a call.

**Google decides, on every call.** Neither the endpoint nor the plugin chooses which calls need an approval: Google evaluates the rules of the Google Admin console (Agents > Agent access management > User review for external agents) on every `tools/call`. These rules apply to external agents calling the MCP servers, not to the REST APIs. Four categories, with Google's defaults:

| Category | Covers | Default |
|---|---|---|
| Internal data access | Reading files, mails, events shared by accounts inside the organization | Allow |
| External data access | Reading files, mails, events owned or shared by accounts outside the organization | Require user approval |
| Internal collaboration | Creating, editing, sharing with accounts inside the organization | Require user approval |
| External collaboration | Creating, editing, sharing with accounts outside the organization (external mail, external guests) | Require user approval |

Private actions that affect only the signed-in user, such as creating a Gmail draft, run without approval. With *Require user approval*, the user may answer "always allow", after which the matching calls of the same agent pass without a prompt, unless the administrator unchecks *Except when user always allows*. An administrator can also *Block* a category.

**What each endpoint does with a call that needs an approval:**

| | `/mcp/v1` | `/mcp/v1self` (shipped) |
|---|---|---|
| OAuth scopes | Same | Same |
| Call that needs no approval | Runs | Runs |
| Call that needs an approval | Google answers a form (`input_required`, form elicitation); the client shows it to the user, then retries the call with the answer | A list or search returns only what needs no approval, **without saying anything was left out**; a direct call is blocked (`APPROVAL_REQUIRED`) |
| Tools | All the tools of the server | Only those useful without approval (Gmail: no `send_message`, `reply`, `forward`) |
| Client requirement | Implement form elicitation | None |

`/mcp/v1` does not ask for an approval on every call, only on those the rules require; `/mcp/v1self` never asks, it leaves out or refuses. The plugin does not implement form elicitation, so it uses `/mcp/v1self`: on `/mcp/v1`, every call needing an approval would fail instead of returning what is readable.

**Consequence with the default rules.** *External data access* requires an approval, so on `/mcp/v1self`:

- `gmail_search` leaves out the mails exchanged with accounts outside the organization (received from them or sent to them). The agent is not told: it sees fewer messages than the mailbox holds, believes it saw everything, and cannot explain why. Reading such a message directly is refused `APPROVAL_REQUIRED`.
- Drive and Calendar lists leave out, likewise, the files and events owned or shared by accounts outside the organization.

**To read what is left out**, three ways, each with its cost:

1. **Google Admin console**: set *External data access* to *Allow*, for the organization, an organizational unit or a group. No release. The setting applies to every external agent of the targeted users, not only to AgentOS: it is a decision of the Workspace administrator.
2. **Form elicitation in the plugin**, then `/mcp/v1` in `service-endpoints`: the approvals Google asks for would be relayed to the user in AgentOS, case by case or "always allow". A development, not available today.
3. **Back to REST**: remove the service from `service-endpoints`. No release, and the REST APIs are not subject to these rules. On Gmail, REST reads a body only when the message is a single inline `text/plain` part: most mails written in Gmail (multipart, HTML) are then unreadable, their headers staying visible.

### Infrastructure rationale

The plugin depends on the deployed `agentos-http-plugin` through PF4J `Plugin-Dependencies` and Gradle `compileOnly`. It reuses the public `net.HttpClientHolder`, `OutboundUrlPolicy` and `BoundedBodyReader` primitives, not the OpenAPI tool/catalogue/cache/auth/response-shaping pipeline. This avoids copying the HTTP transport or introducing an unconstrained generic proxy. Jackson, OkHttp, Kotlin, SDK and PF4J remain host-provided; klogger follows existing plugin packaging. Deploy both plugin JARs together. Missing HTTP dependency is a PF4J load failure, not an insecure fallback.

A trusted corporate proxy may perform DNS resolution itself; enforce public destination policy at the proxy and preserve Google TLS trust validation. Like all plugins, this code trusts the host runtime, native credential provider and Google service responses. It is not a sandbox against a hostile JVM plugin or administrator.

## Configuration example (synthetic IDs only)

```yaml
name: GOOGLE_TEAM
integrationType: GOOGLE_WORKSPACE
authSettingName: GOOGLE_READ_ONLY
autoGrant: false
parameters:
  drive:
    enabled: true
    allowedSharedDriveIds: [example_shared_drive_id]
    blockedSharedDriveIds: [example_blocked_drive_id]
    allowMyDrive: false
    downloadDirectory: "{{CASE_EXCHANGE}}"  # long and binary files go to google-drive/ in the case files
    maxDownloadBytes: 20971520
  calendar:
    enabled: true
    allowMyCalendar: true   # each user's own main calendar, named primary
    allowedCalendarIds: [team_calendar_id@group.calendar.google.com]
  gmail:
    enabled: false          # when true: the whole mailbox, narrowed by requiredLabelIds if listed
    requiredLabelIds: [Label_example]   # optional
  maxPages: 3
  maxItems: 50
  maxOutputChars: 16384
```

A second integration for writes, bound to its own Auth Setting requesting `gmail.compose` and/or `calendar.events`:

```yaml
name: GOOGLE_WORKSPACE_COMPOSE
integrationType: GOOGLE_WORKSPACE
authSettingName: GOOGLE_COMPOSE
autoGrant: false
parameters:
  gmailDrafts:
    enabled: true
    connectedAccountDomains: []           # empty: any connected account; [example.com] in production
  calendarWrite:
    enabled: true
    allowMyCalendar: true
    writableCalendarIds: []
    allowedAttendeeDomains: [example.com] # required
    connectedAccountDomains: []
```

An integration reading two shared drives and writing to one of them, bound to an Auth Setting requesting `drive.readonly drive.file`:

```yaml
name: GOOGLE_DRIVE_RW
integrationType: GOOGLE_WORKSPACE
authSettingName: GOOGLE_DRIVE_RW
autoGrant: false
parameters:
  drive:
    enabled: true
    allowedSharedDriveIds: [example_drive_a, example_drive_b]   # both readable
    downloadDirectory: "{{CASE_EXCHANGE}}"                       # also lets drive_upload take a source file
  driveWrite:
    enabled: true
    writableSharedDriveIds: [example_drive_b]                   # example_drive_a stays read-only
    allowMyDrive: false
    maxUploadBytes: 5242880
```

Create the IntegrationConfig at platform or namespace-shared scope. `GOOGLE_WORKSPACE` is in the default user-scope-denied list because a personal overlay could widen shared object policy. If you override `AGENTOS_INTEGRATIONS_USER_SCOPE_DENIED_TYPES`, retain `GOOGLE_WORKSPACE`; list replacement otherwise disables that guard. Administrators and filesystem configuration must be trusted. Avoid allowing users to update shared governance configuration. Arrays in overlays replace rather than intersect.

Bind only the tools needed in the agent's integration allowlist. `autoGrant` is not enabled and this network-reaching type is not in the default auto-grantable list.

## Bypass limits

These rules govern **only this plugin's tools**. The write scopes are wider than the tools: `gmail.compose` lets any holder of the token **send** mail, `calendar.events` lets it change every event of the user's calendars, and `drive.file` lets it create files anywhere in the user's Drive and change or delete every file the application created, whatever the integration. An agent given a write integration must have no HTTP_API, MCP, BASH, Git, browser tool or other connector using the same Auth Setting, and the write Auth Setting must not be shared with read-only integrations. An agent also given HTTP_API, MCP, BASH, Git, browser tools, file access containing tokens, or another Google connector may bypass this perimeter. Do not bind the same broad credentials or give such integrations to a restricted agent. Remove alternate routes, use least-privilege read-only Google accounts/OAuth scopes and enforce Google ACLs/network policy. This plugin does not globally intercept HTTP, retrofit ACLs onto other plugins, revoke saved Google grants, or make Gmail labels a security boundary.

OAuth URL variants are closed: any Auth Setting with a Google endpoint is governed by the Google policy and refused unless it is the exact registered connection (see `provider-domains` in [connection-policies.md](connection-policies.md)), and a third-party discovery document or redirect leading to a Google OAuth endpoint is refused. Still open: a relay that replays the token exchange server-side under a third-party domain (use `STRICT`, or block unapproved OAuth applications in the Google Workspace admin console), and Google secrets in a setting without an endpoint (API key, bearer token).

## Build and deploy

```bash
export JAVA_HOME=/path/to/jdk-25   # Java 25 is required
export PATH="$JAVA_HOME/bin:$PATH"
./agentos/gradlew -p agentos/agentos-google-workspace-plugin test jar
./agentos/gradlew -p agentos deployPlugins
# Restart AgentOS after deploying all plugin JARs and the updated service.
```

The composite build, `deployPlugins` and GitHub release artifact list include the module. Tests use synthetic injected transports and OkHttp interceptors, not Google accounts or production requests. Service tests exercise the real AgentService credential factory/native OAuth lifecycle with synthetic interceptors, saved and refreshed actual grant restrictions, scope omission preservation, and default overlay denial. Calendar tests cover exact 31-day and plus-one-nanosecond boundaries, including timezone-equivalent endpoints. Deploy the updated service as well as the two plugin JARs: the native pre-refresh guard lives in the service, not in a plugin-local OAuth implementation.
