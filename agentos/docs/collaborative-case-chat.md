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

Posting a `HUMAN` message requires Case READ (a direct ADMIN or MEMBER relation on the case, or namespace ADMIN), so that every member of a case can chat with the others. Every other body (`AGENT`, legacy without a mode, answer to a question, re-run) can start an agent turn and requires Case READ and not to be a guest of the case (see Guests below): a non-guest MEMBER of the case can address an agent, a guest gets HTTP 403. Interrupting a run follows the same rule, so whoever can start a run can stop it. Case reads and SSE require Case READ. No namespace-wide membership or new grants are inferred. The author comes from the server session, never request JSON.

The model and the reasoning effort are part of the message: `POST /api/cases/{caseId}/messages` (and the voice message form) accepts an optional `modelName` and `reasoningEffort`, stored on the message (`chosenModelName`, `chosenReasoningEffort`) and used for the agent turn that message starts, field by field before the case default (`Case.modelName` / `Case.reasoningEffort`, set at creation and never changed afterwards), then the agent's own settings. The choice of one participant never applies to the turn of another. An unknown model is not refused: it is stored as sent and the run falls back to the agent's own model, so a model deleted or renamed since the user picked it never blocks a send. A choice sent with a `HUMAN` message, an answer to a question or a re-run is refused with 400 before anything is stored (a re-run keeps the choice of the message it replaces).

### Guests

A case can be shared with a user who holds no role on its namespace (`POST /api/cases/{caseId}/guests`, after an explicit acknowledgement of the namespace risk). That user is a *guest*: computed, not stored (no relation on the namespace, and not a super-admin; `MemberItem.guest`). A guest is always a case MEMBER, never ADMIN: they can read the conversation and the case files and post `HUMAN` messages, but cannot start an agent turn, answer an agent question, re-run, interrupt a run, rewind, upload, or ask a side question (`/btw`, refused with 403). Namespace files stay out of reach (Namespace READ is required). Anything the agents took from the namespace files and wrote into the conversation or the case files is visible to a guest: this is the risk the invitation warns about.

A **project** has guests too (see [projects.md](projects.md)): a user with no relation on the namespace is invited on the project (`POST /api/projects/{id}/guests`), never on one of its cases (`POST /api/cases/{id}/guests` is refused for a project case). They are guests of every case of the project, with exactly the rights above. They also read the project files, which is why the invitation acknowledges the same risk.

An agent can invite a guest with the `ShareCase` tool of the `CASE` integration. The tool shares nothing at first: it suspends the run on a question to the requesting user, written by the server, that names the case and the guest and states the same risk. Only that user's "Share with guest" answer, followed by the agent's identical call (within 30 minutes and before the user's next message), grants the MEMBER role.

## Compatibility limits

Collaboration is request/SSE opt-in rather than a persistent case-wide flag. A legacy client can still explicitly use its historical auto-agent path on the same case. Multi-server cross-process SSE distribution is not added; the existing runtime/event architecture remains process-local. Agent invocation does not expand `/prompt` aliases in explicit AGENT mode; use the legacy path for prompt workflows.
