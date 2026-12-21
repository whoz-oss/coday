# Chat bridge

> **Go-live precondition: AgentOS users must have their email.** The bridge identifies the person who writes in the chat by
> the AgentOS `User.email`, and by nothing else. **Nothing in Whoz populates AgentOS user emails yet**: Whoz creates the AgentOS
> users with `externalId` = the Whoz ObjectId and an **empty email**, and the Whoz sync only writes `preferredLanguage` and the
> roles, as the service account. Until a separate **Whoz -> AgentOS email sync** exists, a real Whoz user who writes to Astra
> gets the "account not found" text. Users created locally or for tests need their email set by hand (stored lowercased and
> trimmed). Do not connect a real Slack or Teams workspace before that sync is in place.

Entry point that lets a Whoz user talk to Astra from a chat platform (Slack, Teams, Google Chat) through a third-party chat
bridge. The bridge posts each chat event to AgentOS; AgentOS **continues one Astra conversation per user, namespace, channel
and thread** (a new one on the first message, found again on the next ones), as the user (found by email only, never
created), and posts the outcome of each message back to the bridge. Contract: Lumisdata Product API 2.4.0
(`conversation.channel` and the optional, opaque `conversation.threadId`). Code: `io.whozoss.agentos.chatbridge`.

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
| `AGENTOS_CHAT_BRIDGE_CONVERSATION_PER_MESSAGE_CHANNELS` | | Comma-separated channel names (as in `conversation.channel`, e.g. `SLACK,TEAMS`) whose top-level messages are each their own conversation (interim, see "One conversation per message (interim)"). The default of `application.yml` is `SLACK`; the Kotlin default is empty, which is off: one conversation per channel. When not empty, `AGENTOS_CHAT_BRIDGE_ANSWER_URL` must end with `/product/answers` |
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
6. the user context cannot be resolved: the generic error text.
7. the `conversation.threadId` is invalid (see below): the generic error text. No case is created and the message is **not**
   merged into the conversation of the channel.

None of them looks a case up or creates one.

## Trust assumptions

To confirm in the security review before the bridge is connected to a real workspace:

- **The email is the identity.** The bridge finds the user by email only. If two users share an email, the bridge refuses. The email
  is expected to come from the Whoz sync (see the go-live precondition above).
- **KNOWN RISK: a user can claim another user's email.** A user can currently edit their own email through `PUT /api/users/{id}`, so
  they could claim the email of another user and write to the bridge as them. This is handled in a separate follow-up (email
  sync/management between Copilot and Coday; follow-up ticket to be created) and must be settled before the bridge is connected to a
  real workspace. The bridge is disabled by default (`agentos.chat-bridge.enabled=false`).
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

## The conversation

### The key is a persistent contract

A conversation is a case whose internal property `externalThreadId` holds its key. The key is stored on the case and compared
**whole, by equality, never as a prefix**. **Its format and meaning never change** once cases carry it: a change would orphan
every existing conversation.

| `conversation.channel` / `threadId` | Key |
|---|---|
| `SLACK`, no thread | `chat-bridge:SLACK` |
| `SLACK`, thread `1700000000.0001` | `chat-bridge:SLACK:1700000000.0001` |
| `TEAMS`, no thread | `chat-bridge:TEAMS` |
| absent, blank, with `:` or a space, over 32 characters | `chat-bridge:UNKNOWN` |

- The channel is used only if it matches `[A-Za-z0-9_]{1,32}` (so `SLACK:evil` is never used, it reads `UNKNOWN`).
- The thread must be non-blank, at most 256 characters, with no whitespace and no control character. An invalid one is
  **refused** with the generic error text; it is never merged into the channel conversation.
- `chat-bridge:SLACK` and `chat-bridge:SLACK:123` are two conversations, and so are `...:17` and `...:170`.
- The key is internal: it appears in no REST request or response (`CaseDto` has no such field), and a web edit of the case
  keeps it.

### Which case a message continues

The target is the **latest non-removed case, in the namespace of the tenant, whose key equals the key above, that this user
created (`createdBy`, set by the bridge at creation) and on which this user still holds a direct `ADMIN` relation**. One indexed
query (`case_creator_external_thread`, on `(createdBy, externalThreadId)`), no scan.

- Another user's case is never used, even if it is shared with the user as ADMIN: the lookup is per creator.
- A case created on the web, by a continuation, a sub-case or the case starter is never used: it has no key.
- A case deleted on the web, or on which the user lost the ADMIN relation, is not used: the next message **creates a new case**.
- Super-admins get no special case: they must hold the direct ADMIN relation as anyone does (the bridge gave it to them).
- A new conversation of a channel is titled `Astra on <Channel>` (`Astra on Slack`, `Astra on Google Chat`; `Astra on Chat` for an
  unknown channel; the assistant name is the setting). A thread conversation keeps the default title and is named by the usual
  automatic naming, which only touches blank or default titles.
- Finding or creating the case and sending the message are serialised per (user, namespace, key) by a striped lock of 64
  entries, held until the message is accepted and never while waiting for the reply. Two simultaneous first messages create one case.

### What happens to a message, by state of the conversation

Checked in this order, after the access checks above. "Nothing added" means no message, no answer and no run.

| State of the case | What is posted | Added? |
|---|---|---|
| none yet | the case is created, the message sent. If the message does not get in and the case is still empty, the case is deleted again and the answer neither links nor names it | yes |
| `IDLE` | the reply of this turn, prefixed with the name of the agent that wrote it: `[ProfileCaretaker] Here is the profile summary...` | yes |
| a turn is running or claimed (`RUNNING`, `PENDING`) | "still working" text, with the case link | no |
| the run is held at its cost limit | "Astra paused this request: it reached its cost limit. You can continue it in Astra on Whoz." (plus the link): **every** message of the conversation gets it, until someone continues or stops the run on the web | no |
| persisted `RUNNING`/`PENDING` but nothing runs it (a hard stop, a restart) | "Astra's previous request in this conversation did not finish. Open the conversation in Astra on Whoz to continue it." | no |
| an unresolved confirmation (`PendingConfirmationEvent`) | `[Agent] <what the agent asks>`, then "continue on the web" (unprefixed), with the link | no |
| an unanswered **choice** question (single or open) | `[Agent] <the question and its options>`, then "continue on the web" (unprefixed) | no |
| an unanswered **OAuth** question | "Astra needs you to authorize an access to continue. You'll find this conversation in Astra on Whoz." (this text only: it is complete, nothing follows it). The authorization URL (it carries the state and the PKCE challenge of the flow) is **never** sent to the chat, in the reply of a turn that raised it as in a later message | no |
| an unanswered **free-text** question addressed to **another user** | `[Agent] <the question>`, then "continue on the web" (unprefixed) | no |
| an unanswered **free-text** question addressed to this user or to nobody | the reply after the answer | the message is stored as **the answer**; the runtime links it and resumes the agent |
| a question already answered on the web | the reply to the new turn | yes: the runtime resumes it as for any message |
| `ERROR` or `KILLED` | the case is **reopened** (`CaseService.reopenCase`), then as `IDLE` | yes |
| `ERROR`/`KILLED` that cannot be reopened, or whose turn fails again right after the reopen | "Astra can't continue this conversation. Delete it in Astra on Whoz, then send a new message to start a new one." (plus the link) | no / the turn ran |
| the service **refuses** the case (closed, gone, its workspace is being removed) | the same delete-the-conversation text: the refusal is permanent for that case, so "try again" would be false | no |
| the turn ended with no agent message | the error text, at once (no wait for the 270 s watch) | yes |

**The case link is optional.** An instance may not know the URL of the web app (`case-link-template` empty): then no link is ever added,
and every text above is complete without one (none says "see the link"). When a template is set, the link is appended on its own
line after the sentence, never inside it.

**Stuck.** A case is stuck when it is persisted `PENDING`/`RUNNING` and nothing of this process runs it: no runtime in memory, or a
runtime that was rebuilt around such a status after a restart and has not been claimed or launched since. A runtime this process
created or launched is never stuck: a `PENDING`/`RUNNING` one is "still working", **including in the instant between a send and the
start of its `run()`**. The stuck text does not say "try again", because a retry cannot succeed: **a hard crash strands the conversation
from the chat side until someone acts on the web** (continue or stop it there; this is what the ticket requires, AC5). Letting the
chat heal such a conversation by itself is a follow-up.

The guard reads the **whole** log, not only the last turn. A leading `@mention` keeps routing as for a web message, and so does the
fallback to the namespace default agent (or `agentos.defaults.agent-name`), with its `WarnEvent`: the text is sent as written.
A `/prompt` alias expands as on the web; the first message it stores is the one the reply is read after.

### Threads in Slack and Teams

(For the channels listed in `conversation-per-message-channels`, the behaviour differs: see "One conversation per message (interim)".)

- A **top-level message** (a Slack DM message, which has no `conversation.threadId`) belongs to the **channel case**
  `chat-bridge:<CHANNEL>`, titled `Astra on <Channel>`. The contract (Lumisdata Product API 2.4.0, `Conversation.threadId`: "absent
  outside any thread"; fields that are null are omitted from the body) means a top-level message carries **no** `threadId` at all.
  Only a missing thread id means "no thread": an **empty string is treated as invalid** and refused with the error text (a blank
  id is a malformed message, not the channel), never read as the channel.
- **Where the reply is placed is decided by the bridge**, not by AgentOS. In contract 2.4.0 the `Answer` object has `answerId`,
  `markdown` and `actions` only, and "the answer goes where the question was asked". AgentOS sends no thread.
- The **first message of a new thread** is the first message of **that thread's case** (`chat-bridge:<CHANNEL>:<thread>`).
- A **later reply inside a thread whose id AgentOS has never seen** starts a **new** case, which has **no memory** of the channel case:
  the thread id of a message that began as a top-level message is only known once the user replies in it. This is an accepted limit of
  WZ-36548; carrying the context over is a follow-up ticket.

### Agent name prefix

Every reply **an agent wrote** is posted with the agent's name in square brackets in front: `[ProfileCaretaker] Here is the profile
summary...`, so that the chat user sees who answered. It is one code path for every channel (Slack, Teams, Google Chat, an unknown
one): nothing in it is channel-specific.

- **Format:** `[<Name>] ` (bracket, name, bracket, one space), then the agent's text unchanged. The Markdown of the text is never touched.
- **Source of the name:**
  - for an answer, the author (`Actor.displayName`, role `AGENT`) of the agent message that is posted, i.e. the **last** message with
    text of the reply window: with two agents in one turn the name is the one of the last;
  - for a question, the name of the agent that asked it (`QuestionEvent.agentName`);
  - for a confirmation, the author of the agent message that words it.
  A message that is blocked by such a question (`ChatBridgeSendResult.Blocked`) carries the same name.
- **Only what an agent wrote is prefixed:** the answer, and the agent's wording of a question or confirmation. **Never** a text AgentOS
  writes itself: refusals, the error, still-working, cost-limit, stuck and delete-the-conversation texts, the authorization sentence,
  the confirmation fallback sentence, and the "continue on the web" invitation that follows a question (the prefix goes on the agent's
  wording only; the invitation follows, unprefixed).
- **Unknown name:** a missing, blank or all-removed name (`[]`, `[ ]`, `<>`) gives **no prefix at all**, never `[]`.
- **Sanitising.** The name is set by an admin and ends up in a Markdown renderer and in Slack or Teams, so it goes through a short
  whitelist. It is NFC-normalised first (a decomposed `Cafe` + accent and a precomposed `Café` give the same result). Then:
  - **kept:** letters of any script, digits, spaces, and `- _ . ( ) & ' + , ! ? # % =`; and combining marks, but **only right after a
    kept letter, digit or mark** (so Hindi, Hebrew with niqqud and Thai names survive). `Reporter (beta)` reads `[Reporter (beta)]`,
    `C++ Helper`, `R&D Bot`, `O'Brien` and `Q&A` are unchanged;
  - **removed, leaving no gap:** everything else: `[ ] < > * ` ~ \ : / | @ ^ { } $ ; "`, controls, format characters (zero-width, bidi
    overrides, byte-order mark), emoji and other symbols; and, explicitly, the four invisible Hangul filler letters (U+115F, U+1160,
    U+3164, U+FFA0), which are letters and would otherwise be kept. `x](https://evil)` reads `[x(httpsevil)]`, `<!channel>` reads
    `[!channel]`, `@here` reads `[here]`;
  - **also:** whitespace runs (Unicode space separators included) become one space, a run of `_` becomes one (`a__b___c` reads
    `a_b_c`: the bridge renders `__x__` as bold), the result is trimmed and cut to **64 code points** (never inside a surrogate pair).
  With this the name **cannot open a Markdown link, a mention or emphasis**, and cannot write a second bracketed prefix. Accepted
  losses, because names are set by admins: a mark at the start of the name, after a space or after punctuation is dropped, so a name
  made only of marks gives **no prefix**; the cut at 64 code points can separate a mark from its base; invisible marks (variation
  selectors, combining grapheme joiner) that follow a kept letter are kept; a name made of letters and dots such as `evil.com` is kept
  as written, and a chat client may auto-link it.
- **Never twice:** a text that already starts with `[<same name>]` followed by a space, a tab, a line break or the end of the text is
  not prefixed again (compared after sanitising, case-sensitive); applying the function twice gives the same result as once. A text that
  starts with another bracketed token (`[Note] ...`) or with the same name glued to the text (`[Astra]x`) still gets the real prefix. A
  reply that is posted again for a **replayed** event goes through the same code and carries exactly one prefix.
- **What changes for users:** answers had no prefix before this change.

### The reply

The reply is what the agent wrote **in the turn of this message**: the events after the message (or answer) that was stored for
the event, up to, excluding, the next user message or answer. A message a person types on the web while the turn runs, before the
agent replies, does not change what the chat receives. The reply is prefixed with the agent's name (see below). Events are read from the live runtime in memory, not from the database.
The wait is coroutine work and ends on a terminal status or `IDLE` for this turn; `PENDING` is set before the message is stored,
so the `IDLE` of an earlier turn is never taken for this one.

## One conversation per message (interim)

> **Interim.** This exists because the bridge answers a top-level message at top level, not in a thread, and never tells AgentOS
> the id of the message it posted. It applies to the channels listed in `conversation-per-message-channels`; the default
> configuration lists only Slack. **Remove it** when the bridge answers inside a thread under the user's message, or returns the id of
> the message it posted (see the questions for the bridge team at the end of this section).

**Per channel** (`agentos.chat-bridge.conversation-per-message-channels`, env `AGENTOS_CHAT_BRIDGE_CONVERSATION_PER_MESSAGE_CHANNELS`, a
comma-separated list of channel names compared with the sanitised `conversation.channel`, trimmed, blanks ignored). `application.yml`
defaults it to `SLACK`; the Kotlin default is empty. For a channel that is not listed, or with an empty list, everything above applies
unchanged: one conversation per channel, and no proactive call is ever made. AgentOS code names no channel.

### What it does for the user

- **Every message typed outside a thread is its own conversation**, with its own context. Without this, a whole DM is one
  conversation whose context only grows.
- **Reply in a thread** to continue one: under **your own message**, or under **the answer of Astra**. Both continue that conversation.
- A message typed outside a thread always starts a new conversation, even right after another one.
- Channels that are not listed (Teams, Google Chat, an unknown channel in the default configuration) are **not** changed: they keep the behaviour above.

### The rules

These are exact: a thread reply is mapped **only by ids** (equality), never by a time window, an order, a guess or a notice.

1. **The key of a top-level message** (D2). An event of a listed channel with no `conversation.threadId` and a usable `input.messageId` is its
   own conversation: key `chat-bridge:<CHANNEL>:<part>`, where `<part>` is the text after the **last** `/` of `input.messageId`
   (`<conversationId>/<part>`), accepted only if it is a valid thread id (non-blank, at most 256 characters, no whitespace or control
   character: the rule of `conversation.threadId`). For Slack, `<part>` is the message timestamp, as before. This key has the shape of a
   thread key: the title stays the default and the usual naming applies; lookups stay equality-only. A top-level event whose message
   id is missing or has no valid part falls back to the channel conversation `chat-bridge:<CHANNEL>` and is answered by callback; it is
   logged (no id, no text) and counted (`kind=fallback`).
2. **The key of the bot's message** (D3). The case carries a second internal key, `externalReplyThreadId`
   (`chat-bridge:<CHANNEL>:<botThread>`), the thread of the message the bot posted. Same isolation as the first key (namespace, creator, direct
   ADMIN, not removed, equality, latest first), its own index `case_external_reply_thread_creator`, never in a REST body. It is written by
   a narrow `SET` of that property only, never by a full save of the case, which would race with a status change.
3. **A thread reply** (D4) with the channel listed and a valid `threadId`, looks for its case inside the lock of that key,
   in this order, all by exact id:
   1. the case whose own key is `chat-bridge:<CHANNEL>:<threadId>` (a reply under **your** message; counted `exact`);
   2. the case whose bot message key is `chat-bridge:<CHANNEL>:<threadId>` (a reply under **the bot's** answer; counted `reply`);
   3. **lazily**: for at most **5** candidate cases (this user, namespace, created by them, direct ADMIN, key of this channel, reply key not
      known yet, newest first; a prefix seek on `case_creator_external_thread`, so bounded by this user's own chat cases), the status of their proactive message is asked from the bridge; the candidate whose status is `SENT`
      with **exactly** this thread id is the case; its reply key is stored and it is continued (counted `lazy`). **The cap bounds how many
      cases are ASKED; it never selects**: the order of the candidates only decides which five are asked, and the case is the one the
      bridge says has exactly this thread id. A status that is unknown (404), `FAILED` (it was never delivered, so it has no thread), not
      `SENT`, another thread id, an error or an exception skips the candidate and never fails the event. The step is bounded: at most 5
      candidates **and at most 4 seconds in all**, each call cut after about 2 seconds. This runs while the lock of the conversation is
      held, so a slow bridge must not hold it: when the time is spent, the candidates not asked yet are skipped, and the reply starts a
      **new** case (**fail open**: a degraded bridge makes a reply under a bot message start a new conversation rather than block; this is
      accepted);
   4. otherwise a **new** case keyed by the thread, as for any thread (counted `new`). A matching case beyond the fifth candidate, or beyond
      the time budget, is not found: it is a new case.
4. **The first answer goes through the proactive API** (D5). For a top-level event handled by rule 1 (everything that is posted and
   belongs to a case; refusals before any case keep the callback):
   1. `POST <bridge>/product/messages` with `messageId = agentos-case-<caseId>` (our idempotency key, at most 128 characters),
      `tenant`, `to = [{email}]` (the email **trimmed**, not lower-cased), `channels = [<CHANNEL>]` (the channel of the event) and one answer
      `{answerId = case id, markdown}`, where `markdown` is exactly what the callback would have carried (the agent name prefix included);
   2. **a `202` only says the bridge queued the message**: it can still fail afterwards (no installation, unknown user, missing
      `im:write` scope, user not reachable). So the status of the message is read **before** the event is closed (up to 5 polls, about
      300 ms apart, a few seconds at the most, far inside the 5 minutes the bridge keeps an event open), and what it says decides:

      | Answer of the bridge | What AgentOS does | Counter `proactive{result=...}` |
      |---|---|---|
      | `202`, then status `SENT` with a thread id | the thread is stored as the reply key, **then** the event is closed with an **empty** callback | `sent` |
      | `202`, then status `FAILED` | the answer was **not** delivered: it is posted by the normal callback, in full (the code of the failure is logged, as a class only, never a person or a text) | `sent`, `failed_delivery` |
      | `202`, then `QUEUED`, `RETRYING`, unknown (a status the bridge does not document is treated as not yet known), an error, or polls used up | the bridge retries by itself: the event is closed **empty** (never risk a double delivery), the reply key stays unset and a later reply finds the case lazily | `sent`, `pending` |
      | `409` (the message exists with other content) | read exactly like a `202`: the status is polled, and the same three rows apply | `conflict`, then as above |
      | anything else (5xx, timeout, 4xx, no email) | the same request is made **once more** (idempotent by its id); if that fails too, the answer goes by the callback | `retry_failed`, `callback_fallback` |

      The event is closed exactly once per attempt, empty or full. The empty close is attempted **twice** (same event id and sequence, the
      bridge deduplicates); a final failure is logged by class only and counted `close_failed`.
5. **Later events inside a thread** carry a `threadId` and are answered by the normal callback: the bridge posts them in the thread.

**Replay.** The same top-level event after a restart goes through the same code: the same case (deterministic message event id), no
second user message, the **same** proactive message id, hence no second message (idempotent at the bridge).

### What it needs

- The Slack app needs the **`im:write`** scope (the bridge opens the DM when it posts on our initiative).
- `answer-url` must end with **`/product/answers`**: the proactive URLs are derived from it by replacing that tail with
  `/product/messages` and `/product/messages/status`. With the setting on, a bridge that does not meet this refuses to start, naming
  the setting and never its value.
- The proactive API is signed like the answers (same headers, same secret); no bearer token is needed.

### What is lost when the proactive API fails

| What happens | What the user gets | What is lost |
|---|---|---|
| `202`, status `SENT` | the answer as a Slack message of its own, with a thread | nothing |
| `202`, status `FAILED` (no installation, unknown user, missing `im:write`, not reachable) | the answer, by the normal callback, in full | the thread link only |
| `202`, status still `QUEUED`/`RETRYING`/unknown after the polls | the answer, as a Slack message, when the bridge delivers it (it retries) | the reply key is not stored now: a later reply under it is found lazily, or starts a new case |
| `5xx`, timeout or refusal twice | the answer, by the normal callback, in full | the thread link only |
| `409` | as `202`: the status decides | nothing, or as above |
| the closing callback fails twice | the answer was already delivered as a Slack message | the bridge keeps the event open until its own timeout; counted `close_failed` |

An answer is never lost because the proactive API failed: it either goes out as a message of its own, or by the callback. The one case
that cannot be told apart is "still pending": the bridge says it will deliver, so the event is closed empty rather than risk the user
getting the answer twice. If the bridge then never delivers, the user sees nothing for that message; this is what the `pending` counter
is for.

The reply key (`externalReplyThreadId`) is written by a narrow write and **preserved** by the full saves of an up-to-date case. A full
save of a case that was read **before** the narrow write and saved **after** it (a status change or the automatic naming, within the
few milliseconds between a read and its save) writes the old empty value back. Accepted: the lazy search heals it when the case is among
its 5 candidates, and otherwise a reply under the bot message starts a new case.

### Counters

`agentos.chatbridge.thread.resolution{kind=exact|reply|lazy|new|fallback}`,
`agentos.chatbridge.thread.lazy{result=matched|none|budget_exhausted}` and
`agentos.chatbridge.proactive{result=sent|conflict|retry_failed|callback_fallback|failed_delivery|pending|close_failed}`: see
[metrics.md](metrics.md). Each resolution of a thread reply is also logged once, with ids only.

### Known limits

- **Behaviour change for listed channels, relative to master:** the old channel case `chat-bridge:<CHANNEL>` is **no longer continued**
  (intended): a new message makes a new conversation. Existing channel cases stay on the web.
- The list of conversations grows by one per message; with Git workspaces enabled, each case has its own workspace.
- A reply in a thread under a **refusal** text (account not found, access denied, ...) starts a fresh case: a refusal belongs to no case.
- The lazy rule asks at most 5 cases. Beyond that a reply under an old answer whose key was never stored starts a new case.
- Channels that are not listed are unchanged.
- A duplicate message can only happen if a proactive POST was **accepted by the bridge but its response was lost, twice**: the
  second attempt is idempotent by message id and returns the existing message, so in practice a duplicate needs the bridge itself to
  have failed to deduplicate.

### To remove when the bridge can do it, and the questions for the bridge team

Remove this section, the setting, the proactive clients and the second case key when the bridge **answers in a thread under the user's
message**, or **returns the id of the message it posted** in the answer callback. Questions for the bridge team:

1. Can an answer to a top-level Slack event be posted **in a thread under the user's message** (the contract says "the answer goes
   where the question was asked")?
2. Can `POST /product/answers` return the Slack `ts` of the message it posted?
3. Is `conversation.threadId` guaranteed equal to the `ts` of the parent message for every reply in a thread, including a reply under a
   message posted through `/product/messages`?
4. How long is the status of a proactive message readable (the contract says 7 days after expiry), and does `SENT` always carry a
   `threadId`?

## Behaviour

- Request check, in this order: bearer token, declared `Content-Length` (over 1 MiB: `401`) - both **before the body is read** -,
  then the body itself (at most 1 MiB actually read, whatever it declares, else `401`), signature
  (by default `v0=` + hex `HMAC-SHA256(secret, "v0:" + timestamp + ":" + rawBody)`; version, algorithm and header names are the
  `SIGNATURE_*` / `*_HEADER` settings above; timestamp within 5 minutes). Token and signature are compared in
  constant time. Any failure answers `401` with an empty body.
- `MESSAGE` with a `TEXT` input: `202`, the work runs in the background. Any other event type: `204`. Unreadable body or no `eventId`: `400`.
- Only `conversation.channel` and `conversation.threadId` of the body are read for the conversation. Both come from the signed
  body; the unsigned `X-Lumisdata-External-Id` header is still never read.
- Logs: the message of an ERROR or WARN line carries ids and exception class names only, never message text, an email, a secret or
  a raw `tenant.id`. A failed event is logged at ERROR with its stack trace (the message text is still ids and the class
  only). The stack trace of an undelivered answer is logged at DEBUG only, because its exception text may include the answer URL. A rejected request (bad token, bad signature, unreadable body), a repeated event and a started case are logged at DEBUG
  only: **enable DEBUG on `io.whozoss.agentos.chatbridge` to diagnose a rejected token or signature**, otherwise an operator sees
  nothing at INFO. DEBUG logs may contain message content or an email. The startup line `bridge enabled: ...` stays at INFO.
- The endpoint never resolves or creates a user from a header (the authentication filter skips this path).
- Texts posted by AgentOS itself are in `ChatBridgeTexts` (English only; the product and assistant names come from the settings).
  Four are the wording of WZ-36398 (with "user" for "account"); the bridge-misconfigured, no-agent, still-running, cost-limit,
  confirmation-fallback, authorization-fallback, stuck and delete-conversation texts are derived and may be replaced by product.
- **Cost hold.** A run held at its cost threshold, waiting for a human decision, leaves the case `RUNNING` and writes no event, so
  asking `RunCostService` is the only way to tell it from a busy run. The watch asks after each 2 s slice, so a hold is noticed within
  a few seconds, not at once, and the chat gets the cost-limit text: "Astra paused this request: it reached its cost limit. You can
  continue it in Astra on Whoz." (plus the case link when a template is set). No new conversation is offered, because none would be
  started: while the case is cost-paused, every chat message of that conversation gets this text and adds nothing, until someone
  continues or stops the run on the web.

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

## Deduplication and restarts

Two layers, so that a retry of the bridge never runs a message twice:

1. **L1, in memory, by `eventId`:** the Caffeine cache `chatBridgeEventIds` of the Spring `CacheManager`
   (`ChatBridgeCacheConfiguration`), bounded by `agentos.chat-bridge.dedup-max-entries` (default 10,000), entries expiring after
   `agentos.chat-bridge.dedup-ttl-minutes` (default 60). A repeat inside the window is acknowledged with `202` and dropped.
2. **L2, in the case log:** the message (or the answer to a question) is stored with a **deterministic event id**,
   `UUID.nameUUIDFromBytes("chat-bridge:<tenant.id>:<eventId>")`, scoped by tenant. Before anything else, under the conversation
   lock, the processor looks that id up **in any case**. Found: nothing is created, claimed or stored, and the answer is computed
   from what is **already logged** after that message:
   - a finished agent reply is posted again;
   - no reply and nothing running it (the process died with the turn): the **stuck** text, at once;
   - still running: waited for as usual.

   When a `/prompt` alias expands to several messages, the id goes on the first one, which is the anchor.

So after a restart, a replay inside the bridge's 5-minute window creates no second case and stores no second message.
**Still lost:** a process that crashes after the `202` and before posting never posts that answer; the bridge posts its own
"no answer in time" after 5 minutes. Persistent deduplication across several instances beyond this is not provided.

## Preconditions and limits of the deployment

- **One active AgentOS instance, or sticky routing per user.** The live runtimes (`activeRuntimes` in `CaseServiceImpl`) are per
  JVM. A second instance would see a case another one is running as "stuck" and answer the stuck text ("did not finish, open the
  conversation on the web"), and would not know that a run of the first one is busy.
- **Direct messages only.** The Slack app manifest subscribes to `message.im` only. For Teams, direct-message-only is an
  **assumption**: without a thread id, every Teams chat of a user collapses into the one conversation `chat-bridge:TEAMS`.
- **Git workspaces:** with `agentos.git.workspaces.enabled`, every case gets its own workspace, so thread conversations (one
  case per thread) can cost more than channel ones.
- **Super-admins can use the bridge**, like any user. The signed `tenant.id` decides the namespace and a super-admin passes the
  namespace checks of every namespace that has an `externalId`: link a super-admin's email only to a bridge you control.
- **Stop and Kill between the claim and the launch** (the time of the prompt lookup, i.e. the same window as a web message):
  a **Stop is lost** in both configurations, the launch resets it and the turn runs. A **Kill** is honoured with a launch gate
  (Git workspaces); **without a gate** the message is stored, the turn is launched on the evicted runtime and the case ends
  `ERROR` and not `KILLED`, as a web message does today. The turn then ends in `ERROR` with no reply, so that message gets the
  generic error text; the next message finds a case in `ERROR`, reopens it, and goes on (or gets the delete-conversation text if the
  reopen is refused).

## Known limits

- **Creating a conversation is not atomic with the web.** When a new case cannot take its first message, it is deleted again only if
  it is still empty; the check and the deletion are two steps. A message stored from the web in those few milliseconds, in a case the
  user has never seen (they have not been shown it yet), would be deleted with it. Accepted: it needs the user to find and write into a
  case that exists for milliseconds, and the case is soft-deleted, not destroyed.
- **Late answers**: a case still running when the 270 s watch ends gets the still-running text. Its real answer is never
  posted to the chat, because the bridge closes the event 5 minutes after it was sent: it stays on the web.
- One attempt to post an answer, no retry. If the bridge is down, the case still completes and stays visible on the web.
- Confirmations, choice questions and authorizations of Astra cannot be answered from the chat: the user is invited to continue on the
  web, and the conversation does not go on until they are settled there. A free-text question can be answered from the chat.
- Only the text of a message is handled: attachments and rich content are ignored.
- **The signature settings cover the version label, the algorithm and the header names only.** A bridge version that changes how
  the signed text is composed, not just its version label, still needs a code change in `ChatBridgeSignature`.
- **Emails stored before the lower-casing** with a mixed-case or padded value are not found until their record is saved again: they get
  the account-not-found text. The lower-case
  backfill of existing rows remains a separate story.
- **Only the last agent message of a handed-back turn is posted.** Text the agent already wrote is dropped when the run is held at its
  cost limit, still running at the end of the watch, or failed.
- **Cost hold, known limits:**
  1. A held run has no timeout and keeps its case `RUNNING` until someone continues or stops it on the web. The bridge does not
     stop it.
  2. The confirmation question and its buttons cannot yet be forwarded to the chat: a later ticket.
  3. While the run is held, a new message of the conversation gets the cost-limit text and is not added; once it is settled on the web
     it goes on in the same case, with its cost threshold (platform default 2, unless the namespace sets one).
  4. What happens to a held run when AgentOS restarts is unverified.
  5. A hold that starts in the last slice before the 270 s watch times out is reported as still running, not as a cost limit.
