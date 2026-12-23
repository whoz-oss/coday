# Collaborative case chat

The existing message endpoint supports explicit, opt-in team discussion without changing old agent clients.

## Message modes

`POST /api/cases/{caseId}/messages`

```json
{"content":"Let's agree on the proposal first.","mode":"HUMAN"}
```

HUMAN persists the authenticated user's MessageEvent and broadcasts it on the case event stream. It does not resolve prompts, select an agent, launch a run, generate an AI title, answer a pending agent question, or interrupt an active agent. A person mentioned with `@handle` gets a `case.mention` notification in their inbox (shown by the Companion when it is open); it does not turn the message into an agent invocation.

```json
{"content":"@researcher Summarize our discussion.","mode":"AGENT","agentName":"researcher"}
```

AGENT requires one exact deployed agent name accessible to the authenticated sender in the case namespace. Invalid/unavailable/ambiguous targets produce HTTP 400, without fallback to a default agent. A leading mention, if present, must agree with agentName. Selection uses the validated target, not legacy fuzzy mention resolution. The normal execution loop receives all case discussion events, including passive human messages. Active or admitted turns produce HTTP 409 rather than losing a second invocation silently.

`agentName` is allowed only with AGENT. `answerToEventId` is allowed only without an explicit mode: normal question/answer interactions retain their existing behavior. Omit mode for legacy agent turns, prompt commands and question answers. Old clients are unchanged.

## Live team subscriptions

Open `/api/cases/{caseId}/events?includePreviousEvents=true&collaborative=true`.

The collaborative opt-in restores/keeps a runtime for an inactive persisted case without executing an agent. Otherwise a reader who connected before the first team message, or after a server restart, would only receive history followed by stream closure. The default remains legacy inactive-case replay behavior. SSE channel stays `case-event`, with CaseEvent subtype in `data.type`.

## Persistence and permissions

Passive MessageEvents carry `startsAgentTurn:false`. Historical events default to true. The marker survives Neo4j persistence and soft deletion. Runtime turn boundaries and execution authorization use invoking messages only, so another participant's mid-run discussion cannot steal the invoking user's identity or hide the active selection. Passive events remain visible in the discussion and agent context.

In the agent context a passive message is rendered `<user name="…" addressed="false">…</user>` (an invoking message, and every historical event, stays `<user name="…">…</user>`), and the agent instructions end with one static sentence explaining that marker: such a message is a discussion between the people of the case, context and not a request addressed to the agent.

Posting a `HUMAN` message requires Case READ (a direct ADMIN or MEMBER relation on the case, or namespace ADMIN), so that every member of a case can chat with the others. Every other body (`AGENT`, legacy without a mode, answer to a question, re-run) can start an agent turn and requires Case WRITE: a caller who can read the case but not write it gets HTTP 403. Case reads and SSE require Case READ. No namespace-wide membership or new grants are inferred. The author comes from the server session, never request JSON.

### Guests

A case can be shared with a user who holds no role on its namespace (`POST /api/cases/{caseId}/guests`, after an explicit acknowledgement of the namespace risk). That user is a *guest*: computed, not stored (no relation on the namespace, and not a super-admin; `MemberItem.guest`). A guest is always a case MEMBER, never ADMIN, so they never hold Case WRITE: they can read the conversation and the case files and post `HUMAN` messages, but cannot start an agent turn, answer an agent question, re-run, rewind, upload, or ask a side question (`/btw`, refused with 403). Namespace files stay out of reach (Namespace READ is required). Anything the agents took from the namespace files and wrote into the conversation or the case files is visible to a guest: this is the risk the invitation warns about.

A **project** has guests too (see [projects.md](projects.md)): a user with no relation on the namespace is invited on the project (`POST /api/projects/{id}/guests`), never on one of its cases (`POST /api/cases/{id}/guests` is refused for a project case). They are guests of every case of the project, with exactly the rights above, since a project member never holds Case WRITE on a case they are not a direct ADMIN of, and a guest is never ADMIN. They also read the project files, which is why the invitation acknowledges the same risk.

An agent can invite a guest with the `ShareCase` tool of the `CASE` integration. The tool shares nothing at first: it suspends the run on a question to the requesting user, written by the server, that names the case and the guest and states the same risk. Only that user's "Share with guest" answer, followed by the agent's identical call (within 30 minutes and before the user's next message), grants the MEMBER role.

## Web client composer

In a room case (shared with another person, or with invited agents), the AgentOS web client shows a recipient pill next to the input and chooses the request shape from it. A message goes `AGENT` to the agent of the last turn (the last `AgentSelectedEvent`), else to the namespace default agent; a leading `@agent` addresses that agent for that message. It goes `HUMAN` for `/off`, for "Team only" chosen in the pill, for a leading `@member`, while a turn is running, for guests and for members without Case WRITE. A `/…` prompt command uses the legacy path (no mode). When an `AGENT` post is refused with 409 because a turn started meanwhile, the client posts the message again as `HUMAN`. A solo case is unchanged (legacy path). The API above is not changed by this.

## Compatibility limits

Collaboration is request/SSE opt-in rather than a persistent case-wide flag. A legacy client can still explicitly use its historical auto-agent path on the same case. Multi-server cross-process SSE distribution is not added; the existing runtime/event architecture remains process-local. Agent invocation does not expand `/prompt` aliases in explicit AGENT mode; use the legacy path for prompt workflows.
