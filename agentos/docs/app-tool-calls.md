# App tool calls

`POST /api/apps/tool-calls` lets an **app** — a service such as coday-durable or Factory — call one
integration tool directly, without an agent run. It is for calls where the service already knows the
tool and the exact payload (create this Jira ticket from this brief, open this pull request): going
through an LLM to fill that form costs tokens and adds a way to fail.

```
POST /api/apps/tool-calls
X-AgentOS-App-Key: <app secret>
<the usual identity headers of the user the app acts for>

{ "namespaceId": "…", "toolName": "ATLASSIAN__createJiraIssue", "payload": { … }, "caseId": null }
```

```json
{ "app": "coday-durable", "toolName": "ATLASSIAN__createJiraIssue", "success": true,
  "output": "…", "structuredOutput": { … }, "errorType": null, "errorMessage": null }
```

## Gates

All three are required:

| Gate | Refusal |
|---|---|
| `X-AgentOS-App-Key` matches a registration in `agentos.apps.registrations` (constant-time compare) | 401 |
| `toolName` is in that registration's `tools`, and `namespaceId` in its `namespaces` when set | 403 |
| the authenticated caller can READ the namespace (the right that lets them run an agent there), and the case when `caseId` is given | 403 |

The call runs **for the caller**: their effective integration configs (platform → namespace → user
overlays) and their credentials. An app never gets more than what that user's agents could already do,
and only the tools its registration lists.

```yaml
agentos:
  apps:
    registrations:
      - name: coday-durable
        key: ${AGENTOS_APP_CODAY_DURABLE_KEY:}     # blank = registration disabled
        tools: [ATLASSIAN__createJiraIssue, ATLASSIAN__searchJiraIssuesUsingJql]
        namespaces: []                            # empty = any namespace the user can read
```

## Running in a case

With an optional `caseId` (the caller must be able to READ that case, which must belong to the namespace),
the integrations are adjusted exactly as for an agent run of that case: the same `RunIntegrationCustomizer`
chain. A `GIT` integration then works in the case family's worktree, with the repository and main branch
recorded when the family was equipped, and the write check on that workspace still applies. This is how
Factory creates the work branch and opens the pull request of a workflow run in code, in the run's root
case, where its agent steps worked. A worktree still being prepared, or failed, answers `TOOL_NOT_AVAILABLE`.

```yaml
      - name: factory
        key: ${AGENTOS_APP_FACTORY_KEY:}
        tools: [GIT__git_status, GIT__git_create_branch, GIT__git_commit, GIT__git_push, GIT__git_create_pull_request]
```

## Where a case's worktree is

`GET /api/apps/case-workspaces/{caseId}` (same `X-AgentOS-App-Key`) tells an app that runs commands in a
case family's worktree itself — Factory's `build` and `tests` code steps, on the same host as AgentOS —
where that worktree is. The public `GET /api/cases/{caseId}/workspace` view carries no filesystem path;
this one does, so it needs `caseWorkspaces: true` on the registration (403 otherwise) and a caller who
can read the case and the family's owner case.

```json
{ "caseId": "…", "equipped": true, "rootCaseId": "…", "status": "READY",
  "repositoryPath": "/data/exchange/…/repo", "branchName": "factory/BUG-7", "baseSha": "…", "failureReason": null }
```

`repositoryPath` is set only while `status` is `READY`: a caller must wait on `REQUESTED` / `PREPARING`
and fail on anything else, never fall back to another directory. `equipped: false` for a family without
a Git workspace, or when `agentos.git.workspaces.enabled` is off.

```yaml
      - name: factory
        key: ${AGENTOS_APP_FACTORY_KEY:}
        tools: [GIT__git_status, …]
        case-workspaces: true
```

## Credentials, never interactive

There is nobody to answer an authorization question, so the credential is resolved before anything runs:

- OAuth settings: the user's stored token, refreshed when it expired (`OAuthFlowService.resolveStoredOAuthCredential`);
- API key / bearer / basic settings: the user's credential row, else the setting's static secret.

When none is usable the response is `success: false`, `errorType: AUTHORIZATION_REQUIRED`, and no
integration is instantiated. The user authorizes the integration once — from the app's own Connect
button (below) or from any agent chat in that namespace; later app calls reuse and refresh the stored
token.

## Connections (an app's Connect button)

Same gates as a tool call (app, namespace READ), for the integrations the app's grants touch:

| Endpoint | Answer |
|---|---|
| `GET /api/apps/connections?namespaceId=` | one entry per integration: `status` `CONNECTED` / `AUTHORIZATION_REQUIRED` / `NOT_NEEDED` / `NOT_CONFIGURED`, `authSettingName`, `authType`, `canAuthorize`, `expiresAt` |
| `POST /api/apps/connections/{integration}/authorize` `{namespaceId}` | `{authorizationUrl}` (or `{error}`): open it in a popup |
| `GET /api/apps/connections/{integration}/tools?namespaceId=` | the granted tools of that integration with their input schemas |

`authorize` starts the same OAuth flow as a chat (`OAuthFlowService.startAuthorization`, PKCE, dynamic
client registration for MCP servers) but hands the URL back instead of asking a question. The provider
redirects to the AgentOS callback page (`AGENTOS_OAUTH_REDIRECT_URI`), which posts the code from the
user's AgentOS session; the token is stored for that user. The flow waits `agentos.oauth.flow-timeout-minutes`
(2 by default); the app polls `connections` to see the integration become `CONNECTED`.

Grants accept `INTEGRATION__*` for every tool of one integration. With `agentos.apps.require-key: false`
(`AGENTOS_APPS_REQUIRE_KEY`, the default for trials) an app is recognised by `X-AgentOS-App-Name` alone.

## Outcomes

Tool-level outcomes are a 200 with `success` / `errorType`, so an app can tell "refused" (4xx) from
"ran and the tool said no":

| `errorType` | Meaning |
|---|---|
| `AUTHORIZATION_REQUIRED` | no usable credential for the integration's auth setting |
| `TOOL_NOT_AVAILABLE` | the namespace has no such integration for this user, or it provides no such tool |
| `TOOL_ERROR` | the tool threw |
| anything else | the tool's own error type |

Only the integration that owns the tool (`INTEGRATION__…` prefix) is instantiated. Every call is logged
with app, user, namespace and tool; payloads are not logged.

Unlike the debug `POST /api/tools/invoke` (namespace admin only, synthetic context without credentials),
this endpoint is meant for unattended production use.
