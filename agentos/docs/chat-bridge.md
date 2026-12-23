# Chat bridge

Entry point that lets a Whoz user talk to Astra from a chat platform (Slack, Teams, Google Chat) through a third-party chat
bridge. The bridge posts each chat event to AgentOS; AgentOS sends it to **the case of its conversation** (a new one when there is none)
as the user (found by email only, never created) and posts the outcome back to the bridge. Contract: Lumisdata Product API
2.5.0 (bridge 1.4.0 or later for threads). Code: `io.whozoss.agentos.chatbridge`.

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
| `AGENTOS_CHAT_BRIDGE_SIGNATURE_VERSION` | | Version label of the signature, letters or digits. Default `v0` (header value `v0=<hex>`, signed text `v0:<timestamp>:<body>`) |
| `AGENTOS_CHAT_BRIDGE_SIGNATURE_ALGORITHM` | | HMAC algorithm: `HmacSHA256` (default), `HmacSHA384` or `HmacSHA512`. Weaker digests are refused |
| `AGENTOS_CHAT_BRIDGE_TIMESTAMP_HEADER` | | Name of the timestamp header, default `X-Lumisdata-Timestamp`. Also the name sent on answers |
| `AGENTOS_CHAT_BRIDGE_SIGNATURE_HEADER` | | Name of the signature header, default `X-Lumisdata-Signature`. Must differ from the timestamp header and not be `Authorization` |
| `AGENTOS_CHAT_BRIDGE_PRODUCT_NAME` | | Name of the product in the texts AgentOS writes to the chat. Default `Whoz`, not blank |
| `AGENTOS_CHAT_BRIDGE_ASSISTANT_NAME` | | Name of the assistant in those texts. Default `Astra`, not blank |
| `AGENTOS_CHAT_BRIDGE_CASE_LINK_TEMPLATE` | | Link of a case on the web. Empty (default): no link is ever added. Otherwise an `http(s)` URL that contains `{caseId}`; `{namespaceId}` and `{namespaceExternalId}` are optional and replaced when present. Answers that point to the web carry it on its own line. Example: `https://app.example.com/agentos/home?ns={namespaceId}&case={caseId}` |

`answer-url` should be `https` unless both ends are on a private network: the body is signed and no secret travels in it, but the
message content would be in clear text over plain `http`.

An enabled bridge with a missing or invalid setting refuses to start. The error names the setting, never its value.
It refuses a signing secret shorter than 32 characters, and an inbound token equal to the signing secret.

The answer URL comes from these settings only: a request cannot choose it. The other two things a request could try to
steer are decided as follows:

- **The namespace** is the one whose `externalId` is the `tenant.id` of the event. `tenant.id` is the customer's **External ID**
  typed by the administrator in the bridge; the convention is to type the Whoz federation id, which is the namespace `externalId`.
  It is part of the signed body. The `X-Lumisdata-External-Id` header repeats it but is **not signed** and is never read. The value
  is used exactly as received and must match `^[A-Za-z0-9._-]{1,64}$` before anything is looked up: that also keeps the personal
  namespaces (`user:<id>`) out of reach.
- **The agent** is the one the namespace decides, as for any message typed on the web: the default agent of the namespace, else
  the platform default. A text that starts with `@name` goes to that agent instead (among the agents deployed to the user; the
  match is by prefix). The text is sent as written.

Refusals are messages posted after the `202`, never HTTP errors, in this order (each posts one message and creates nothing):

1. `tenant.id` absent or not matching the pattern: "This chat integration is not configured correctly." (WARN log)
2. no active user, or several, for the email: the account-not-found text.
3. no namespace with that external id: the access-denied text (WARN log). It is the same text as the next one on purpose, so that
   the answer does not tell which namespaces exist.
4. the user cannot read the namespace: the access-denied text.
5. no usable default agent for the user in that namespace: its own no-agent text (WARN log, no values).

## Trust assumptions

To confirm in the security review before the bridge is connected to a real workspace:

- **The email is the identity.** The bridge finds the user by email only, and a user can edit their own email (`PUT /api/users/{id}`,
  existing behaviour, not changed here). A user could claim the email of a chat user who has no AgentOS account yet. If two users share
  an email, the bridge refuses. No right is escalated. The email is expected to come from the Whoz sync, which overwrites it.
- **The bridge secret is the boundary.** Whoever holds the token and the signing secret can act as any linked user: keep them in the secret store.
- **The agent's tools run with the user's rights** on every message: choose the namespace default agent and its toolset accordingly.
- **A wrong `tenant.id` can only reach a namespace where the resolved user has READ and a usable agent.** A super-admin passes both
  checks in every namespace (super-admins already hold all permissions on the instance), so a bridge that asserts a super-admin's
  email reaches every namespace that has an `externalId`. There is no code guard against it: do not link a super-admin's email to a
  bridge you do not fully control.
- **Email aliases are not resolved.** An email that differs from the stored one (plus-addressing, a mail alias) finds nobody and
  gets the account-not-found text. Emails are stored lowercased and trimmed (`user_email` index), and the lookup normalises the
  email it is given the same way.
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
  (by default `v0=` + hex `HMAC-SHA256(secret, "v0:" + timestamp + ":" + rawBody)`; version, algorithm and header names are the
  `SIGNATURE_*` / `*_HEADER` settings above; timestamp within 5 minutes). Token and signature are compared in
  constant time. Any failure answers `401` with an empty body.
- `MESSAGE` with a `TEXT` input: `202`, the work runs in the background. Any other event type: `204`. Unreadable body or no `eventId`: `400`.
- Logs: an ERROR or WARN line carries ids only, never message text, an email, a secret or a raw `tenant.id`; the event id is the bridge's,
  cleaned. A failed event is logged at ERROR, and the failures of a conversation (reopen, release, node save, start of a case) at WARN,
  each with its stack trace. A message dropped as busy, blocked by a pending input or recognised as a replay is logged at DEBUG; a
  conversation that cannot continue or is re-pointed to a new case, at WARN. The stack trace of an undelivered answer is logged at DEBUG
  only, because its exception text may include the answer URL. A rejected request (bad token, bad signature, unreadable body), a repeated
  event and a started case are logged at DEBUG
  only: **enable DEBUG on `io.whozoss.agentos.chatbridge` to diagnose a rejected token or signature**, otherwise an operator sees
  nothing at INFO. DEBUG logs may contain message content or an email. The startup line `bridge enabled: ...` stays at INFO.
- The endpoint never resolves or creates a user from a header (the authentication filter skips this path).
- Texts posted by AgentOS itself are in `ChatBridgeTexts` (English only; the product and assistant names come from the settings).
  Four are the wording of WZ-36398 (with "user" for "account"); the others (bridge-misconfigured, still-running, cost-limit,
  confirmation-fallback, busy, authorization, cannot-continue) are derived and may be replaced by product. A text the agent wrote
  (an answer, or the wording of a question or confirmation) is prefixed `[AgentName] `; the name keeps letters, digits, spaces and
  `-_.` only (no link or mention can come out of it), at most 64 characters, and no name means no prefix. No text of AgentOS is
  ever prefixed.
- **Cost hold.** A run held at its cost threshold, waiting for a human decision, leaves the case `RUNNING` and writes no event, so
  asking `RunCostService` is the only way to tell it from a busy run. The watch asks after each 2 s slice, so a hold is noticed within
  a few seconds, not at once, and the chat gets the cost-limit text: "Astra paused this request: it reached its cost limit. You can
  continue it in Astra on Whoz." (plus the case link when a template is set).

## Conversations

A message continues the case of its conversation; the first message of a conversation starts it. The event may carry
`conversation.{channel, conversationId, threadId, newThreadId}` (contract 2.5.0).

- **Key.** `ChatBridgeEvent.Conversation.keyParts()` is the only bridge-aware code: `[channel, conversationId, threadId ?: newThreadId]`.
  `conversationKey(namespaceId, userId, parts)` (`ChatBridgeConversation.kt`) hashes them, unambiguously, with SHA-256. The namespace and
  the user are part of it: nobody shares a case. Raw conversation ids are never stored or logged. Never the `messageId`: a reply's own id differs.
- **Storage.** One node `ChatBridgeConversation {id = key, caseId, lastEventId, modified}`, read and written by id only (a unique constraint
  backs `findById`). No `@Version`: a second `save` of a key replaces its case. Nodes are never deleted. `lastEventId` is null on nodes
  written before it existed. A new conversation saves its node **before** the first message: a failed save fails the turn (the error
  text is posted, the half-started case is soft-deleted, nothing is left to fork the conversation at the next message).
- **Threads.** Slack and Google Chat: a top-level message starts a new case, the bridge opens a thread under it (`newThreadId`), and
  every callback of that event carries `thread: true`, refusals and errors included. A reply in that thread has
  `threadId == newThreadId` and continues the case. Teams (no thread) and a bridge older than 1.4.0 (no `newThreadId`): one case per
  `(namespace, user, channel, conversationId)` for ever. Without a `conversationId`: a new case each time, nothing stored.
- **Which case.** In this order: no node, or its case is missing or soft-deleted, or in another namespace, or the user lacks
  `WRITE` on it: a new case, the node re-pointed. A `WRITE` check that says no is asked once more before it counts as a refusal, because
  `PermissionServiceImpl.hasPermission` also answers false, uncached, when it fails: the second look only helps against such a transient failure,
  a real refusal (cached for its TTL) stays one. A check that says yes is asked once. Persisted `RUNNING`/`PENDING` and no live runtime (a crash): the cannot-continue
  text, nothing added (the conversation stays on that case until it is deleted on the web). `ERROR`/`KILLED`: reopened; a refused
  reopen, or a turn that fails right after a reopen, gives the cannot-continue text. Otherwise: continued.
- **One message at a time per conversation.** The turn is claimed (`CaseRuntime.claimPending`) first. A claim refused (the previous
  message is still being answered) gets the busy text, or the cost-limit text when the run is paused; the message is **dropped, not
  queued**. A claim is released, in memory, whatever goes wrong before the message is stored. 4096 coroutine locks, picked by key,
  serialise the resolve-claim-store sequence of one conversation; they are never held while waiting for the reply. The messages of one
  conversation are therefore serialised, and a burst on one conversation can delay other conversations that hash to the same lock, for
  the length of the resolve and claim steps (4096 locks make this rare).
- **Pending input**, read from the event log each time. A **confirmation** not resolved (whole log), a **choice** question
  (`SINGLE_CHOICE`, `OPEN_CHOICE`) not answered since the user's last turn, and a free-text question addressed to **another user**
  block the message: it is not sent, and the question is posted with the invitation to continue on the web. A free-text question for
  this user or nobody is **answered** by the message (stored as an `AnswerEvent`, the agent resumes). A stale question never blocks.
  An **OAuth** question never blocks, and its URL is never sent to the chat: when a turn ends on one, the authorization sentence is posted.
  Deviations from WZ-36548 AC7 ("whatever the turn"), for its security review: OAuth does not block, a choice blocks only after the
  user's last turn, and a question already answered on the web is not pending, so the message simply continues the case.
- **Replay.** The in-memory `eventId` cache (below) first, then `lastEventId` of the node. Once a message is stored the node keeps the
  `eventId` that stored it; an event whose id equals it, found with its case alive, is a **replay**: it claims nothing, adds nothing, never
  reopens the case, and only waits for or reads the outcome of that turn (a running turn is waited for, a finished one is read, a case
  without a live runtime in a terminal status reads its persisted status). `lastEventId` is written only after the message was stored, and
  that save is best effort: a failure is logged and does not fail the turn. Limits: only the **latest** event of a conversation is
  recognised (an older id is stored again); a crash between the stored message and the save, or a failed save, lets a replay store the
  message once more; a start that failed after its node save was rolled back (case soft-deleted), so its replay starts a new case and the
  message is not lost. The claim is per process (single instance); the id itself is in Neo4j.
- **Preconditions.** One AgentOS instance (the runtimes, the locks and the claim are per process). A CONTINUE reads the full event log
  of the case up to three times per message: the classification before the turn, the core's own naming check inside `addMessage`, and
  after the turn. Measured at about 16-26 microseconds per event per read on embedded Neo4j (about 580 ms before the turn at 10,000
  events; embedded, not production figures). The growth is linear, and a conversation without a thread (Teams) keeps one case for ever. The two reads of the bridge stay on the database on purpose: the in-memory log of `CaseRuntime` is not the persisted one
  (an OAuth question is stored through the agent context's `emitEvent` and never added to it, as are the status, naming and agent-error
  warning events; the order of events with equal timestamps differs), so reading it would lose the authorization outcome. The read inside
  core's `addMessage` (`CaseServiceImpl`) is known and out of scope here. A web message arriving in the milliseconds between our claim and its
  release can be stored without being run, when a launch gate holds turns.

## Run it locally from IntelliJ

The run configuration of `AgentOSApplication` is not changed by this work. Each developer adds one environment variable to their
own run configuration (Run > Edit Configurations > Environment variables; never put a secret there):
`SPRING_CONFIG_IMPORT=optional:file:${user.home}/.chat-bridge-local.properties`. Spring Boot reads that file, and its values
override the empty defaults of `application.yml`. With `optional:` a missing file is harmless: the chat bridge is simply disabled.
Nothing secret is in the repository.

**The file** `~/.chat-bridge-local.properties` holds these Spring properties (the last three are optional). Create it with `umask 077` (mode 600), keep it
outside every repository, never commit it:

| Property | Value |
|---|---|
| `agentos.chat-bridge.enabled` | `true` |
| `agentos.chat-bridge.answer-url` | the bridge's answers URL, e.g. `http://127.0.0.1:8893/product/answers` |
| `agentos.chat-bridge.inbound-token` | the bearer token configured in the bridge's Product tab |
| `agentos.chat-bridge.signing-secret` | the signing secret configured in the bridge's Product tab; at least 32 characters, different from the token |
| `agentos.chat-bridge.case-link-template` | optional, e.g. `http://localhost:4001/agentos/home?ns={namespaceId}&case={caseId}`; empty for no link |
| `agentos.chat-bridge.product-name`, `agentos.chat-bridge.assistant-name` | optional, names used in the texts |

In the bridge, set the customer's **External ID** to the `externalId` of the namespace of **this instance's own database**: it is
what selects the namespace. The user whose email the chat message carries must exist in this instance with that email (stored
lowercased), must be able to read that namespace, and the namespace (or the platform) must have a default agent deployed to them.

**Local test setup** (in a real deployment the secrets come from your secret store). It builds the file from a running local
`bridge-echo` container, and prints nothing:

```bash
umask 077
{
  echo "agentos.chat-bridge.enabled=true"
  echo "agentos.chat-bridge.answer-url=http://127.0.0.1:8893/product/answers"
  echo "agentos.chat-bridge.case-link-template=http://localhost:4001/agentos/home?ns={namespaceId}&case={caseId}"
  echo "agentos.chat-bridge.inbound-token=$(podman exec sprint_bridge-echo_1 printenv LUMISDATA_ECHO_BEARER_TOKEN)"
  echo "agentos.chat-bridge.signing-secret=$(podman exec sprint_bridge-echo_1 printenv LUMISDATA_ECHO_SIGNING_SECRET)"
} > ~/.chat-bridge-local.properties
chmod 600 ~/.chat-bridge-local.properties
```

A value may contain `=` (base64 padding): no escaping is needed.

**Check** (restart the application from IntelliJ after creating or changing the file):

- `GET /management/health` returns 200.
- The log has `[ChatBridge] bridge enabled: ChatBridgeProperties(enabled=true, productName=Whoz, assistantName=Astra, ...)`, with the token, secret and URLs hidden.
- `POST /api/integrations/chat-bridge/events` without credentials returns **401** when the bridge is enabled, **404** when it is not.

**Bridge Product tab:** URL `<instance>/api/integrations/chat-bridge/events` (from the bridge container, the host is
`host.containers.internal`), authentication `BEARER` with the inbound token, the same signing secret, and an empty health URL.

**No log file.** The application only has a console appender: `logging.file.name` has no effect. To keep the log, tick "Save
console output to file" in the Logs tab of the IntelliJ run configuration.

## Known limits

- **The in-memory deduplication is keyed by `eventId` only**, never by conversation or case. It is the Caffeine cache `chatBridgeEventIds` of the Spring
  `CacheManager` (`ChatBridgeCacheConfiguration`), bounded by `agentos.chat-bridge.dedup-max-entries` (default 10,000) whose entries expire after `agentos.chat-bridge.dedup-ttl-minutes`
  (default 60). An event id that has expired, has been evicted or is lost by a restart is processed again, but if it is the latest event
  of its conversation, `lastEventId` makes it a replay (see Conversations): the message is not added again and the reply of its turn is
  posted again. An older event, an event without a conversation, a failed or interrupted save of `lastEventId` are processed again in full:
  the message is added a second time and answered a second time. Size eviction is not strictly oldest-first, so under heavy load an id can be evicted before its time to live
  ends. With several AgentOS instances, a retry that lands on another instance is processed again too.
- **Late answers**: a case still running when the 270 s watch ends gets the still-running text. Its real answer is never
  posted to the chat, because the bridge closes the event 5 minutes after it was sent: it stays on the web.
- One attempt to post an answer, no retry. If the bridge is down, the case still completes and stays visible on the web.
- Confirmations and choice questions of Astra cannot be answered from the chat: the user is invited to continue on the web, and
  the conversation is blocked until they are resolved there. A free-text question is answered by the next message.
- A conversation's case grows without bound (Teams: one case per chat for ever); the event list is read whole, up to three times per message (see Preconditions).
- **The signature settings cover the version label, the algorithm and the header names only.** A bridge version that changes how
  the signed text is composed, not just its version label, still needs a code change in `ChatBridgeSignature`.
- **Emails stored before this change** with a mixed-case or padded value are not found until their record is saved again (profile
  edit, sync): they get the account-not-found text. Migrating existing rows is a separate change.
- **Only the last agent message of a handed-back turn is posted.** Text the agent already wrote is dropped when the run is held at its
  cost limit, still running at the end of the watch, or failed.
- **Cost hold, known limits:**
  1. A held run has no timeout and keeps its case `RUNNING` until someone continues or stops it on the web. The bridge does not
     stop it.
  2. The confirmation question and its buttons cannot yet be forwarded to the chat: a later ticket.
  3. A new message of the conversation gets the cost-limit text again while the run is held (it is not queued).
  4. What happens to a held run when AgentOS restarts is unverified.
  5. A hold that starts in the last slice before the 270 s watch times out is reported as still running, not as a cost limit.

## Capacity notes

- **Deduplication cache.** The default of 10,000 entries (`agentos.chat-bridge.dedup-max-entries`) for 60 minutes
  (`agentos.chat-bridge.dedup-ttl-minutes`) evicts before its time to live above about 2.8 events per second (10,000 / 3,600 s). Size both
  settings for the peak rate times the redelivery window of the bridge.
- **Permission cache.** A new conversation grants ADMIN on its case, and `PermissionServiceImpl.grantPermission` clears the global permission
  cache: the next message of other users re-reads their permissions once. A CONTINUE does not clear it.
