# Chat bridge

Entry point that lets a Whoz user talk to Astra from a chat platform (Slack, Teams, Google Chat) through a third-party chat
bridge. The bridge posts each chat event to AgentOS; AgentOS starts a **new case** as the user (found by email only, never
created) and posts the outcome back to the bridge. Contract: Lumisdata Product API 2.3.0. Code: `io.whozoss.agentos.chatbridge`.

Off by default (`agentos.chat-bridge.enabled=false`): the endpoint does not exist until it is enabled.

## Settings in AgentOS

Secrets come from the environment only. Never commit a value. The settings below can be given as these environment
variables instead of the properties file described under "Run it locally from IntelliJ".

| Env var | Required | Description |
|---|---|---|
| `AGENTOS_CHAT_BRIDGE_ENABLED` | | `true` to switch the feature on |
| `AGENTOS_CHAT_BRIDGE_INBOUND_TOKEN` | yes | Bearer token the bridge sends. Must differ from the signing secret |
| `AGENTOS_CHAT_BRIDGE_SIGNING_SECRET` | yes | HMAC secret, at least 32 characters: verifies the events, signs the answers |
| `AGENTOS_CHAT_BRIDGE_ANSWER_URL` | yes | `https://<bridge>/product/answers` |
| `AGENTOS_CHAT_BRIDGE_NAMESPACE_ID` | yes | Namespace the cases are created in |
| `AGENTOS_CHAT_BRIDGE_AGENT_NAME` | yes | Agent that answers. Must be deployed to the user |
| `AGENTOS_CHAT_BRIDGE_WEB_BASE_URL` | | Origin of the web app: when set, answers that point to the web also carry the case link, on its own line |

`answer-url` should be `https` unless both ends are on a private network: the body is signed and no secret travels in it, but the
message content would be in clear text over plain `http`.

An enabled bridge with a missing or invalid setting refuses to start. The error names the setting, never its value.
It refuses a signing secret shorter than 32 characters, and an inbound token equal to the signing secret.

The namespace, the agent and the answer URL come from these settings only: a request cannot choose them.

## Trust assumptions

To confirm in the security review before the bridge is connected to a real workspace:

- **The email is the identity.** The bridge finds the user by email only, and a user can edit their own email (`PUT /api/users/{id}`,
  existing behaviour, not changed here). A user could claim the email of a chat user who has no AgentOS account yet. If two users share
  an email, the bridge refuses. No right is escalated. The email is expected to come from the Whoz sync, which overwrites it.
- **The bridge secret is the boundary.** Whoever holds the token and the signing secret can act as any linked user: keep them in the secret store.
- **The agent's tools run with the user's rights** on every message: choose the agent and its toolset accordingly.
- **Use `https`** for the answer URL outside a private network.

## Settings in the bridge (Product tab)

- URL: `<agentos>/api/integrations/chat-bridge/events`
- Authentication scheme: `BEARER`, token = `AGENTOS_CHAT_BRIDGE_INBOUND_TOKEN`
- Signing secret: the same value as `AGENTOS_CHAT_BRIDGE_SIGNING_SECRET`
- Answers URL: the one AgentOS posts to, i.e. `AGENTOS_CHAT_BRIDGE_ANSWER_URL`
- Set `LUMISDATA_PRODUCT_ASK_IDEMPOTENT=true` on the bridge (an environment variable of the bridge itself, not of AgentOS).
  AgentOS deduplicates on `eventId` itself, so the bridge may safely resend.

## Behaviour

- Request check, in this order: body size (at most 1 MiB, else `401`), bearer token, signature
  (`v0=` + hex `HMAC-SHA256(secret, "v0:" + timestamp + ":" + rawBody)`, timestamp within 5 minutes). Token and signature are compared in
  constant time. Any failure answers `401` with an empty body.
- `MESSAGE` with a `TEXT` input: `202`, the work runs in the background. Any other event type: `204`. Unreadable body or no `eventId`: `400`.
- Logs: ERROR and WARN lines carry ids and exception class names only, never message text, an email or a secret. The stack trace is
  logged at DEBUG level and, because the exception messages of the persistence layer or the JSON parser can quote parameters or input,
  DEBUG logs may contain message content or an email.
- The endpoint never resolves or creates a user from a header (the authentication filter skips this path).
- Texts posted by AgentOS itself are in `ChatBridgeTexts` (English only). Four are the wording of WZ-36398; the still-running and
  confirmation-fallback texts are derived and may be replaced by product. So is the temporary line added after a question
  (`WIP_NOTICE`: "Conversation history isn't available in chat yet: each message starts a new conversation."), to remove once
  a chat thread can continue a conversation.

## Run it locally from IntelliJ

The run configuration of `AgentOSApplication` is not changed by this work. Each developer adds one environment variable to their
own run configuration (Run > Edit Configurations > Environment variables; never put a secret there):
`SPRING_CONFIG_IMPORT=optional:file:${user.home}/.chat-bridge-local.properties`. Spring Boot reads that file, and its values
override the empty defaults of `application.yml`. With `optional:` a missing file is harmless: the chat bridge is simply disabled.
Nothing secret is in the repository.

**The file** `~/.chat-bridge-local.properties` holds seven Spring properties. Create it with `umask 077` (mode 600), keep it
outside every repository, never commit it:

| Property | Value |
|---|---|
| `agentos.chat-bridge.enabled` | `true` |
| `agentos.chat-bridge.answer-url` | the bridge's answers URL, e.g. `http://127.0.0.1:8893/product/answers` |
| `agentos.chat-bridge.namespace-id` | the namespace the cases are created in, **from this instance's own database** |
| `agentos.chat-bridge.agent-name` | the agent that answers, e.g. `Coday` |
| `agentos.chat-bridge.web-base-url` | origin of the web app, for the case link, e.g. `http://localhost:4001`; empty for no link |
| `agentos.chat-bridge.inbound-token` | the bearer token configured in the bridge's Product tab |
| `agentos.chat-bridge.signing-secret` | the signing secret configured in the bridge's Product tab; at least 32 characters, different from the token |

The user whose email the chat message carries must exist in this instance with that email, must be able to read the namespace,
and the agent must be deployed to them.

**Local test setup** (in a real deployment the secrets come from your secret store). It builds the file from a running local
`bridge-echo` container, and prints nothing:

```bash
umask 077
NS=<namespace-id>; AGENT=<agent-name>
{
  echo "agentos.chat-bridge.enabled=true"
  echo "agentos.chat-bridge.answer-url=http://127.0.0.1:8893/product/answers"
  echo "agentos.chat-bridge.namespace-id=$NS"
  echo "agentos.chat-bridge.agent-name=$AGENT"
  echo "agentos.chat-bridge.web-base-url=http://localhost:4001"
  echo "agentos.chat-bridge.inbound-token=$(podman exec sprint_bridge-echo_1 printenv LUMISDATA_ECHO_BEARER_TOKEN)"
  echo "agentos.chat-bridge.signing-secret=$(podman exec sprint_bridge-echo_1 printenv LUMISDATA_ECHO_SIGNING_SECRET)"
} > ~/.chat-bridge-local.properties
chmod 600 ~/.chat-bridge-local.properties
```

A value may contain `=` (base64 padding): no escaping is needed.

**Check** (restart the application from IntelliJ after creating or changing the file):

- `GET /management/health` returns 200.
- The log has `[ChatBridge] bridge enabled: ChatBridgeProperties(enabled=true, namespaceId=..., agentName=..., ...)`, with the token, secret and URL hidden.
- `POST /api/integrations/chat-bridge/events` without credentials returns **401** when the bridge is enabled, **404** when it is not.

**Bridge Product tab:** URL `<instance>/api/integrations/chat-bridge/events` (from the bridge container, the host is
`host.containers.internal`), authentication `BEARER` with the inbound token, the same signing secret, and an empty health URL.

**No log file.** The application only has a console appender: `logging.file.name` has no effect. To keep the log, tick "Save
console output to file" in the Logs tab of the IntelliJ run configuration.

## Known limits

- **Deduplication is in memory and keyed by `eventId` only**, never by conversation or case. It is a Caffeine cache bounded by
  `agentos.chat-bridge.dedup-max-entries` (default 10,000) whose entries expire after `agentos.chat-bridge.dedup-ttl-minutes`
  (default 60). An event id that has expired, has been evicted or is lost by a restart is processed again: a second case and a
  second answer. Size eviction is not strictly oldest-first, so under heavy load an id can be evicted before its time to live
  ends. A replay of an event inside the bridge's 5-minute window after a restart runs again and starts another case. With several
  AgentOS instances, a retry that lands on another instance also starts a second case. Persistent, multi-instance deduplication
  is for a later ticket: see WZ-36571 (acceptance test "the same message sent several times creates only one case and one
  reply") and WZ-36548 (case-level thread key `externalThreadId`).
- **Late answers**: a case still running when the 270 s watch ends gets the still-running text. Its real answer is never
  posted to the chat, because the bridge closes the event 5 minutes after it was sent: it stays on the web.
- One attempt to post an answer, no retry. If the bridge is down, the case still completes and stays visible on the web.
- Questions and confirmations of Astra cannot be answered from the chat: the user is invited to continue on the web.
