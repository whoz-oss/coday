# App tool calls

`POST /api/apps/tool-calls` lets an **app** — a service such as coday-durable or Factory — call one
integration tool directly, without an agent run. It is for calls where the service already knows the
tool and the exact payload (create this Jira ticket from this brief, open this pull request): going
through an LLM to fill that form costs tokens and adds a way to fail.

```
POST /api/apps/tool-calls
X-AgentOS-App-Key: <app secret>
<the usual identity headers of the user the app acts for>

{ "namespaceId": "…", "toolName": "ATLASSIAN__createJiraIssue", "payload": { … } }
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
| the authenticated caller can READ the namespace (the right that lets them run an agent there) | 403 |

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

## Credentials, never interactive

There is nobody to answer an authorization question, so the credential is resolved before anything runs:

- OAuth settings: the user's stored token, refreshed when it expired (`OAuthFlowService.resolveStoredOAuthCredential`);
- API key / bearer / basic settings: the user's credential row, else the setting's static secret.

When none is usable the response is `success: false`, `errorType: AUTHORIZATION_REQUIRED`, and no
integration is instantiated. The user authorizes the integration once from any agent chat in that
namespace; later app calls reuse and refresh the stored token.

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
