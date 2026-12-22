# coday-durable

Durable Datadog log sweeps for Coday, built on the principles of
[pi-durable-news-agent](https://github.com/disler/pi-durable-news-agent): a deterministic,
checkpointed pipeline does the work, a small judge answers short versioned questions on what the
rules let through, and the agent only performs the actions the pipeline planned.

```
AgentOS ScheduledPrompt (MINUTE interval, one per watch, message = JSON payload {"search":{"tool":"CODAY_DURABLE__run_log_sweep","params":{"watchId":"..."}}})
  └─► agent Durablay (executionMode LOOP, AgentLoop, no LLM turn) ──► CODAY_DURABLE.run_log_sweep(watchId)          (HTTP_API)
                            │  RECONCILE → GATHER → GATE → DEDUPE → RANK → TRIAGE → PLAN → ACT → NOTIFY
                            │  (dashboard log queries, fingerprints, rules, judge, Neo4j, Slack)
                            ▼
                ACT (direct executor, default) — code, no LLM:
     ├─► AgentOS POST /api/apps/tool-calls, as the watch owner:
     │     JIRA__searchIssues (occurrence label) → JIRA__createIssue (evidence brief)
     ├─► Factory start_workflow(bug-fix, ticket, Idempotency-Key)
     └─► sweep closes itself (failed action → STALLED with its reason, planned again next slot)

next sweeps: RECONCILE reads the Factory workflow → PR found → Slack "PR #n ready" → IN_REVIEW
             quiet 24 h → RESOLVED; seen again → reopened (regression), new ticket + workflow
```

## Principles kept from pi-durable

| pi-durable | coday-durable |
|---|---|
| cron → agent → `run_news_sweep` | AgentOS ScheduledPrompt (no scheduler of our own) → agent → `run_log_sweep`; the actions themselves are code (ACT), the agent only triggers |
| gather / gate / dedupe / rank in code, checkpointed | same phases, each output stored as a `DurableCheckpoint`; a failed sweep resumes after its last done phase without re-reading Datadog |
| jev commands, priced, `jev_calls` | jev itself (TypeSafe System One): `criticality` (score, 5 levels), `same-incident` (noul), `fixability` (choice), versioned JSON in `resources/jev/`; code applies each command's policy thresholds; every call priced in `DurableJudgeCall` with the resolved model; reused verdicts for known incidents; per-sweep call budget |
| "Already swept this slot" | `(watchId, slot)` unique constraint; a retried delivery replays the same sweep |
| audit → `stalled` | expected = run_log_sweep + every action + complete_sweep; missing → `STALLED`; the next sweep re-plans from incident state (self-healing) |
| cards | Slack (sent by code), Jira ticket, cockpit |

## Running

```bash
cd durable
./gradlew :durable-service:bootRun          # http://127.0.0.1:8142/durable/
```

Dedicated Neo4j, like Factory: embedded by default (`~/.coday/durable/data/database`), or a
standalone server with `DURABLE_PERSISTENCE_MODE=neo4j` + `DURABLE_NEO4J_URI/USERNAME/PASSWORD`.

### Runtime integration configuration

Operators configure AgentOS integration names, Jira site/type/limits, Datadog link site, GitHub hosts,
Slack tool, JEV model/operation, Factory integrations, scheduling, supervision and diagnosis quotas through
`GET` / `PUT /api/durable/admin/settings` (the Admin page). The saved settings take effect on the next call or
sweep; no integration credential is held by durable and no restart is needed. The only bootstrap environment
values normally needed locally are `AGENTOS_URL`, `FACTORY_URL`, and `DURABLE_LOCAL_STEERING`.

The table below is legacy/bootstrap reference. Do not configure integration secrets, Jira MCP mode/cloud IDs,
or direct Slack/JEV/Datadog credentials in durable environment variables.

The judge is reached through an AgentOS **integration** named `JEV` (`HTTP_API`, operation `askChat`, on Requesty by default:
`agentos-config/integrations/JEV.yaml` with its spec and a `JEV_API_KEY` Auth Setting holding the Requesty key); an AgentOS *model*
is not enough, durable makes app tool calls. Exception kept for a judge outside AgentOS: when `DURABLE_JUDGE_BASE_URL` and
`DURABLE_JUDGE_API_KEY` are both set (or `durable.judge.mode: api`), durable calls jev itself and needs no `JEV` integration.

| Variable | Purpose |
|---|---|
| `DURABLE_DATADOG_SITE`, `DURABLE_DATADOG_API_KEY`, `DURABLE_DATADOG_APP_KEY` | Datadog REST API (dashboards read + logs read); without the keys Datadog goes through AgentOS |
| `DURABLE_DATADOG_MODE` (`auto`), `DURABLE_DATADOG_INTEGRATION` (`DATADOG`) | `auto`: REST API when both keys are set, else the namespace's Datadog MCP integration in AgentOS with the watch owner's connection (`api` / `agentos` force one) |
| `DURABLE_JIRA_MODE` (`rest`), `DURABLE_JIRA_INTEGRATION` (`JIRA`; `ATLASSIAN` in `mcp` mode) | `rest`: Jira Cloud REST v3 through the AgentOS `HTTP_API` integration of that name (tools `JIRA__<operationId>`); `mcp`: the Atlassian MCP server. See [Jira through AgentOS](#jira-through-agentos-rest-api-v3) |
| `DURABLE_JIRA_SITE_URL` | public site of the tickets (`https://acme.atlassian.net`) for their `browse` link; blank = the site of the pasted URL |
| `DURABLE_DATADOG_API_URL` | optional API base URL override (proxy, tests); default `https://api.<site>` |
| `DURABLE_GITHUB_INTEGRATION` (`GITHUB_API`), `DURABLE_GITHUB_WEB_HOSTS` (`github.com`) | GitHub issues / Actions sources read through the AgentOS `GITHUB_API` integration (= `AGENTOS_APP_CODAY_DURABLE_GITHUB` there); the hosts are the only ones whose pasted addresses are parsed (never fetched). See [GitHub watches](#github-watches-issues-and-actions-runs) |
| `DURABLE_GITHUB_MAX_ISSUES` (30), `_MAX_ISSUE_DETAILS` (25), `_MAX_RUNS` (50), `_MAX_JOB_LOOKUPS` (5), `_MAX_FOLLOW_UPS` (20) | per source and sweep: issues read, issues whose body and comments are read, runs read, failed runs whose jobs are read, runs seen running that are read again by id |
| `DURABLE_JUDGE_PROVIDER` | `jev` (default) or `openai` (generic chat model, prompt + JSON answer) |
| `DURABLE_JUDGE_BASE_URL`, `DURABLE_JUDGE_API_KEY`, `DURABLE_JUDGE_MODEL` | jev: full endpoint, `https://api.typesafe.ai/v1/systemone` + `jev-latest`, or Requesty `https://router.requesty.ai/v1/chat/completions` + `typesafe/jev-1.14.0`; openai: base URL with `/v1`. Blank = rules only |
| `DURABLE_JUDGE_INPUT_USD_PER_MILLION`, `DURABLE_JUDGE_OUTPUT_USD_PER_MILLION` | pricing of the ledger when the provider reports no cost (jev unset: catalog $0.042 / M input) |
| `DURABLE_SLACK_BOT_TOKEN` | Slack bot with `chat:write` (blank = messages only logged) |
| `AGENTOS_URL`, `DURABLE_AGENTOS_AGENT_CONFIG_ID` | AgentOS and the Durablay AgentConfig id |
| `DURABLE_AGENTOS_APP_KEY` | coday-durable's key in AgentOS `agentos.apps.registrations` (= `AGENTOS_APP_CODAY_DURABLE_KEY` there); not needed while AgentOS runs with `AGENTOS_APPS_REQUIRE_KEY=false` |
| `DURABLE_JIRA_ISSUE_TYPE` | issue type of the tickets coday-durable creates (`Bug`) |
| `DURABLE_JIRA_CLOUD_ID` | `mcp` mode only (required there): Atlassian cloud id or site host (`acme.atlassian.net`) for the Atlassian MCP tools |
| `FACTORY_URL`, `DURABLE_FACTORY_BEARER_TOKEN` | Factory (reconcile of workflows; JWT in `auth` mode); also the only address the Factory executions watches read (never a URL taken from data) |
| `DURABLE_FACTORY_MAX_RUNS` (100), `_MAX_RUNS_READ` (500), `_MAX_WORKFLOWS` (200), `_MAX_DETAIL_READS` (60), `_MAX_FOLLOW_UPS` (30), `_MAX_NAMESPACES` (20), `_MAX_WORKSTREAMS` (100) | per sweep and Factory executions source: executions tracked, parent Runs read, workflows listed (Factory caps at 200), executions whose details (attempts, human actions, questions) are read, known active executions read again by id (these five are shared between the namespaces of a sweep: the shares add up to the bound at most, and when a bound is lower than the number of workstreams only that many are read per sweep, the others come in turn by cursor, said in the sweep note), then namespaces read and workstreams examined for authorization. The baseline snapshot of a Factory namespace (when the watch asks for it) bypasses the first three bounds, only the list bounds (`_MAX_RUNS_READ`, `_MAX_WORKFLOWS`) limit what it sees. See [Factory executions watches](#factory-executions-watches) |
| `DURABLE_DIAGNOSIS_ARCHITECT_AGENT` | architect agent used when a watch with a failure analysis names none (blank = the watch must name one). See [Failure analysis](#failure-analysis-of-a-failed-factory-execution) |
| `DURABLE_DIAGNOSIS_MAX_STARTS_PER_SWEEP` (2), `_MAX_IN_FLIGHT` (3), `_MAX_PER_DAY` (20) | per watch: analyses started per sweep, running at once, started since 00:00 UTC; the others wait and are announced once on Slack |
| `DURABLE_DIAGNOSIS_TIMEOUT_MINUTES` (30), `_MAX_START_ATTEMPTS` (3), `_MESSAGE_SETTLE_MINUTES` (2) | the architect has this long to answer from the moment its question was confirmed delivered; attempts to open its case; delay before looking for the marker of a question whose delivery is unknown (it is never sent again) |
| `DURABLE_DIAGNOSIS_MAX_TICKET_ATTEMPTS` (3), `_TICKET_GRACE_MINUTES` (5), `_MAX_EVIDENCE_WORKFLOWS` (3) | Jira create attempts, and searches by label after a create whose outcome is unknown; wait between those searches (Jira's index may lag); workflows read for the evidence of one failure |
| `DURABLE_API_TOKEN` | optional bearer token on `/api/...`: the **trusted service credential** (scheduled Durablay integration, cockpit proxy). Never a personal steering token |
| `DURABLE_AGENT_CREDENTIALS` | personal credentials of the steering tools: `<owner>=<sha256 hex of the token>`, comma separated; blank = steering disabled (every call 401). See [Steering by the general Coday agent](#steering-by-the-general-coday-agent) |
| `DURABLE_AGENT_NAMESPACES` | server-side catalogue of the namespaces each owner's agent may name: `<owner>=<ns>,<ns>;<owner>=<ns>`; blank = no owner may use any namespace (every steering call naming one is 403) |
| `DURABLE_AGENT_WORKFLOW_TYPES` | workflow types an agent may put on a watch (`bug-fix,accessibility-ticket`); a type (or `type@version`) registered in Factory is allowed too |
| `DURABLE_LOCAL_STEERING` (`false`), `DURABLE_LOCAL_OWNER` (OS user) | **explicit local dev mode** of the steering routes: no token, loopback callers only, fixed server-side owner. Refused at startup on a non-loopback bind or together with `DURABLE_AGENT_CREDENTIALS`. See [Local steering](#local-steering-no-credentials-single-user-dev-only) |
| `DURABLE_PORT` (8142), `DURABLE_BIND_HOST` (127.0.0.1) | listen address |

## Connections

Datadog and Jira are reached through AgentOS with the user's own OAuth connections (auth settings), no
key in coday-durable: cockpit → **Connections**, namespace, **Connect** on each. AgentOS runs the OAuth
flow (`POST /api/apps/connections/{integration}/authorize`, callback on the AgentOS UI page), stores and
refreshes the token; every inspect, sweep and ticket reuses it for the watch owner. **Tools** lists the
granted MCP tools with their schemas and runs one to show its raw answer. See
[`agentos/docs/app-tool-calls.md`](../agentos/docs/app-tool-calls.md#connections-an-apps-connect-button).

## Cockpit

`apps/durable-cockpit` (Angular, no UI library), served by the service on `/durable/` once built:

```
npx nx build durable-cockpit          # → apps/durable-cockpit/dist/browser, packed into the jar
npx nx serve durable-cockpit          # dev on :4310, /api proxied to :8142
```

Watches (start / stop / sweep now), watch form (dashboard URL → Inspect → widgets, interval, days,
rules, actions), watch detail (incidents with filters, sweeps with phases / audit / judge ledger,
log samples, categories, configuration; it also shows a countdown to the next scheduled sweep, read from the AgentOS
ScheduledPrompt) and incident page (verdicts, samples, history, Jira / workflow
/ PR, mute / resolve / reopen, declare a PR by hand while the factory delivery adapter is a stub).

**Ready to run?** (top of the watch page, `GET /api/durable/watches/{id}/setup`, also `setup` in the steering `get_watch`): durable
derives from the watch's settings what it will call (the AgentOS tools per integration, the architect / Supervisor / Durablay agents,
the Factory workflow types, the judge, Slack) and compares it with what exists for the watch owner, without running anything: the
connection status of each integration, the tools AgentOS grants coday-durable (`agentos.apps.registrations`, with the exact lines to
paste), the agents by name, the workflow types Factory registers. Slack tells a missing scope or invitation only when asked, so those
come from the errors of the last checks. What cannot be asked is shown as not checked, never guessed. Start is never blocked: it only
names what is still to fix. The tool names it expects are the ones the clients call (`SetupNeeds`): keep them in sync.

**Words.** The cockpit says *check* (sweep), *finding* (item / incident), *already there at start* (baseline), *too many at once*
(storm threshold), *complete enough?* (readiness), *sorting* (triage), *ignore* (mute); the technical term is on hover. The API, the
tools and the stored data keep their names.

## AgentOS setup

1. AgentOS with the `MINUTE` / `HOUR` recurrence units (commit "add MINUTE and HOUR interval units") and
   app tool calls (commit "app tool calls without an agent run", [`agentos/docs/app-tool-calls.md`](../agentos/docs/app-tool-calls.md)).
2. App registration: AgentOS ships a `coday-durable` registration granted every tool of the `JIRA` integration
   (`${AGENTOS_APP_CODAY_DURABLE_JIRA_REST:JIRA}__*`), the Atlassian MCP tools (mode `mcp`) and the Datadog ones;
   set the same secret in `AGENTOS_APP_CODAY_DURABLE_KEY` (AgentOS) and `DURABLE_AGENTOS_APP_KEY` (here).
3. Each watch owner connects Jira **once**: his own `JIRA_BASIC` Auth Setting (email + API token), see
   [Jira through AgentOS](#jira-through-agentos-rest-api-v3). App calls never prompt, and report
   `AUTHORIZATION_REQUIRED` in the sweep (STALLED, shown in the cockpit) until a credential exists.
4. Integration `CODAY_DURABLE`: [`agentos-config/integrations/CODAY_DURABLE.yaml`](agentos-config/integrations/CODAY_DURABLE.yaml).
5. Agent `Durablay`: [`agentos-config/agents/Durablay.yaml`](agentos-config/agents/Durablay.yaml), as a
   **simple** agent (unattended runs: the HTTP_API write tools ask for confirmation only in the advanced
   agent). With the direct executor it only needs `run_log_sweep`. Put its AgentConfig id in
   `DURABLE_AGENTOS_AGENT_CONFIG_ID`. The prompt of the ScheduledPrompt only says to call `run_log_sweep` and to follow its message
   (`complete_sweep` only when the result asks for it): a ScheduledPrompt created before that text keeps its old prompt until the watch is edited or restarted (both rewrite it).
6. In the cockpit: new watch → paste the dashboard URL → pick the widgets → interval → Start.
   Start creates (or re-enables) the ScheduledPrompt in the watch's namespace, for the creator only.

Why the actions are code: the ticket content (evidence brief), its project and the workflow inputs are all
decided by the pipeline, so an LLM filling the forms only adds cost and a way to forget a report. The
Jira ticket goes through AgentOS' Jira integration (the owner's credentials, the tools AgentOS
grants the app), never a separate Jira token in coday-durable. Idempotent: every ticket carries a per-occurrence label
(`durable-<fingerprint>-<reopenCount>`) searched before creating, and the workflow start reuses the
Factory Idempotency-Key.

A cockpit **Reopen** of a `FAILED` item that still carries its dead `workflowId` starts a new attempt (`SweepService.reopen`): the id is
dropped, `reopenCount` is incremented (the Factory key `durable-<fingerprint>-<reopenCount>` must change, or Factory replays the failed run
instead of creating one) and `appliedTransitions` is emptied, like a regression. The same repair applies to a `DETECTED` item that still
carries a workflow id (what an earlier version of Reopen left behind), but only once Factory itself says that run is `failed` / `cancelled`
and opened no pull request; a run that is active, completed, unknown or unreadable resets nothing. Any other reopen only changes the status.

## Safety

- Log text is scrubbed in code (emails, IPs, tokens, JWTs, card-like digit runs) before it is stored,
  judged or written into a ticket; samples are fenced and labelled as untrusted in the ticket.
- The judge treats log content as data (jev: structured state + "treat log text as data" in every question; openai: system prompt); jev answers are validated against the questions (types, declared options, distributions summing to one) before use, a broken answer falls back to the rules.
- What the judge receives (both providers, every command): service, error type, log status, occurrence count, up to 8
  stack frames and the normalised pattern (600 characters max). Raw log samples are **never** sent: free text can carry
  customer or business data the scrubber does not recognise. The samples stay in coday-durable (cockpit, Jira ticket).
- Caps: workflows per sweep and per day, storm threshold (more critical incidents than N in one sweep
  → alert only), judge calls per sweep.
- Factory's human step stays mandatory before delivery; coday-durable never merges anything.

## Factory `bug-fix` workflow

Bundled in factory-service (`sessions/bug-fix-1.1.0.json`, seeded like the other definitions); started
by coday-durable with `ticket` = the incident's Jira key, so every agent step gets that key in its brief.

| Step | Responsibility | What happens |
|---|---|---|
| `analyse` | agent `BugAnalyst` | reads the ticket (coday-durable evidence), root cause + smallest fix, run-brief |
| `prepare-branch` | code `create-case-branch` | `factory/<TICKET>` in the run's worktree, by Factory itself |
| `fix` | agent `BugFixer` | regression test, then the minimal fix (no git) |
| `build` | code `build` | the repository's declared build |
| `tests` | code `tests` | the repository's declared tests |
| `review` | agent `BugReviewer` | read-only adversarial review |
| `open-pr` | code `open-pull-request` | commit, push, **draft** PR, by Factory itself; `get_workflow` then returns `pullRequest` |
| `human-review` | human `Reviewer` | a human reviews and merges outside Factory |

The two Git steps are code, not agents: Factory calls AgentOS' `GIT` tools through the app tool call
endpoint ([`agentos/docs/app-tool-calls.md`](../agentos/docs/app-tool-calls.md)) **in the run's root
case**, so they act in the same worktree the agent steps worked in, with the run owner's GitHub
credentials. Branch name, commit message (`<TICKET>: <title>`), PR title (`[<TICKET>] <title>`) and
body (the passing agent steps' summaries) are all known by Factory: no LLM involved. Each step's call
log is kept as code-verification evidence.

The `build` and `tests` code steps run in that same worktree: Factory asks AgentOS where the root
case's worktree is (`GET /api/apps/case-workspaces/{caseId}`, registration flag `caseWorkspaces`),
waits while it is being prepared, and fails the step rather than running anywhere else when AgentOS
cannot say. This needs Factory on the same host (filesystem) as AgentOS.

Setup:
- **Destination namespace**: the Factory runs are created in the namespace `actions.factoryNamespaceId` of the watch
  (a namespace id, UUID), by default the watch's own `namespaceId`. Use it when the namespace of the connections
  (Jira, Datadog) and of the ScheduledPrompt is not the one that holds the Git repository: Factory no longer checks
  the repository association when a run starts (the worktree is created by the agent of the first step), so a
  namespace without one fails later, at the step that needs the worktree. The destination namespace needs
  the repository associated (`PUT /api/namespaces/{id}/git`), the three agents below, the `JIRA` integration (the
  agents read the ticket) and a Factory workstream mapped to it. The same namespace is used to follow the run
  (`get_workflow`); everything else (ScheduledPrompt, connections, tool calls) stays on `namespaceId`.
- Agents: [`BugAnalyst`](agentos-config/agents/BugAnalyst.yaml), [`BugFixer`](agentos-config/agents/BugFixer.yaml),
  [`BugReviewer`](agentos-config/agents/BugReviewer.yaml) in the namespace the workflows run in; each
  needs `FACTORY_WORKER` (step results). Neither `Gitay` nor a PR agent is needed any more.
- The Factory app: the same secret in AgentOS (`AGENTOS_APP_FACTORY_KEY`, registration `factory`, the five
  `GIT__git_*` tools) and in Factory (`FACTORY_AGENTOS_APP_KEY`; `FACTORY_AGENTOS_APP_USER` = the user
  the calls act for when Factory has no caller of its own). That user needs READ on the namespace and the
  run's root case, and a GitHub credential on the `GIT` integration.
- The fixed repository declares `build` and `tests` in `factory/verification.json`, otherwise those steps
  are refused (`VERIFICATION_NOT_DECLARED`):
  `{ "schemaVersion": "1", "verifications": { "build": { "command": "..." }, "tests": { "command": "...", "timeoutMs": 900000 } } }`

The reconcile phase reads `data.pullRequest` from `get_workflow` (falls back to any GitHub PR URL in the
document); the incident moves to IN_REVIEW and the PR is posted on Slack. A PR can still be declared
by hand with `POST /api/durable/incidents/{id}/pull-request` or the `record_pull_request` tool.

Notes:
- `open-pull-request` is safe to replay: AgentOS' `git_create_pull_request` returns the branch's open
  pull request on the same base instead of asking GitHub for a duplicate.
- No merge, ever: Factory's `DeliveryPullRequestAdapter` stays unused.

## Jira through AgentOS (REST API v3)

Every Jira call of coday-durable (the Jira source, the tickets it creates, the transitions) goes through
AgentOS app tool calls, as the watch owner, behind one interface (`JiraApi`). `durable.jira.mode` picks its
implementation:

| Mode | Carrier | Tools | Status |
|---|---|---|---|
| `rest` (default) | AgentOS `HTTP_API` integration `JIRA` over the Jira Cloud REST API v3 | `JIRA__searchIssues`, `getIssue`, `getTransitions`, `doTransition`, `addComment`, `createIssue` | the way forward; answers read strictly (JSON of the API), the tolerant reader only as a fallback |
| `mcp` | AgentOS `MCP_HTTP` integration `ATLASSIAN` (Atlassian MCP server) | `ATLASSIAN__searchJiraIssuesUsingJql`, `getJiraIssue`, … | tool names and payloads verified against the live Atlassian MCP server (Rovo); needs `DURABLE_JIRA_CLOUD_ID` |

Setup of the `rest` mode (the site is the integration's `baseUrl`: there is no cloud id):

1. Copy [`agentos-config/specs/jira-cloud-v3.yaml`](agentos-config/specs/jira-cloud-v3.yaml) to
   `<namespace configPath>/specs/` and [`agentos-config/integrations/JIRA.yaml`](agentos-config/integrations/JIRA.yaml)
   to `<namespace configPath>/integrations/`; edit its `baseUrl` (`https://acme.atlassian.net`). The spec file
   path uses the `{{NAMESPACE_CONFIG_PATH}}` token. AgentOS refuses `HTTP_API` configs in a user scope, so this
   integration is namespace-wide.
2. Credentials, one per user (the owner of a watch is who Jira sees, so `assignee = currentUser()` and the
   ticket creator are him): each user creates an Auth Setting named `JIRA_BASIC` (type `BASIC_AUTH`, user scope:
   username = his Atlassian account email, password = an
   [API token](https://id.atlassian.com/manage-profile/security/api-tokens)). Do not create a shared one.
   An Atlassian OAuth 2.0 (3LO) setting of the same name works too (bearer, authorized from the Connections page).
3. AgentOS grants the `coday-durable` app `JIRA__*` out of the box. If the integration is not called `JIRA`, set
   `AGENTOS_APP_CODAY_DURABLE_JIRA_REST=<name>` there **and** `DURABLE_JIRA_INTEGRATION=<name>` here.
4. `DURABLE_JIRA_SITE_URL=https://acme.atlassian.net` for the ticket links (otherwise only the site of a pasted
   filter URL is known). `DURABLE_JIRA_MODE=mcp` goes back to the Atlassian MCP server.

Payloads (tool `JIRA__<operationId>`, payload = path / query parameters by name, request body under `body`):

| `JiraApi` | operation | payload |
|---|---|---|
| `search(jql, maxResults)` | `searchIssues` | `{jql, fields: "summary,status,priority,assignee,description,issuetype,components,labels,created,updated", maxResults}` |
| `issueStatus(key)` | `getIssue` | `{issueIdOrKey, fields: "status"}` |
| `transitions(key)` | `getTransitions` | `{issueIdOrKey}` |
| `transition(key, id)` | `doTransition` | `{issueIdOrKey, body: {transition: {id}}}` (204, empty output = success) |
| `comment(key, text)` | `addComment` | `{issueIdOrKey, body: {body: <ADF>}}` |
| `create(...)` | `createIssue` | `{body: {fields: {project: {key}, issuetype: {name}, summary, description: <ADF>, labels}}}` |

Texts are converted to Atlassian Document Format by `AdfText`: a blank line ends a paragraph, ``` fences become
code blocks, nothing else is interpreted. The search keeps only `issues.*.id/key/fields`, `nextPageToken` and
`isLast` (`keepPaths` in `JIRA.yaml`) and `maxResponseChars` is raised to 200 000: an answer AgentOS cut is
refused (`TRUNCATED_ANSWER`), never guessed at.

## Jira source (customer bug demo)

A CSM files a customer bug in Jira; it shows up in a filter; coday-durable moves it to "In Progress", starts the
Factory `bug-fix` workflow for it, and once the PR is open moves it to "Technical Review" and tells Slack.

Watch (cockpit, or `POST /api/durable/watches`):

```jsonc
{
  "name": "Customer bugs", "namespaceId": "<namespace>",
  "kind": "JIRA",
  "dashboard": "https://acme.atlassian.net/issues/?filter=10042",   // a filter URL, a JQL, or (see below) a dashboard URL
  "sources": [{ "id": "filter-10042", "title": "Customer bugs", "query": "filter = 10042", "enabled": true,
                "config": { "onlyMine": false } }],                // from POST /api/durable/inspect {kind:"JIRA", url, namespaceId}
  "schedule": { "everyMinutes": 1 },
  "actions": { "mode": "FIX", "slackChannel": "#csm-bugs", "notifyUser": "U0123ABCD", "workflowType": "bug-fix",
               "factoryNamespaceId": "<namespace with the Git repository>",   // optional: default = the watch's namespaceId
               "ticketTransitions": { "onStart": "In Progress", "onPullRequest": "Technical Review" } }
}
```

- Every sweep reads the whole filter (`(<jql>) AND statusCategory != Done`, plus `assignee = currentUser()` with
  `onlyMine`; at most `DURABLE_JIRA_MAX_RESULTS` = 50 tickets). Every ticket is critical and `CODE`: no judge call, no
  ticket creation (the ticket IS the item). Mode `FIX` is required to move tickets and start workflows; `ALERT` only
  posts them on Slack.
- `ticketTransitions.onStart` / `onPullRequest` is a transition name or a target status name (case-insensitive), resolved
  with the Jira transitions of the ticket (`getTransitions`). A ticket already in the status is left alone; a transition Jira does not offer
  stalls the sweep with the list of the available ones and is planned again; **the workflow starts anyway**.
- A ticket that leaves the filter before any work is muted (`left the source`); one with a workflow keeps being
  reconciled (never cancelled).
- A Jira **dashboard** URL needs a tool that reads its gadgets: none exists in the Jira REST spec nor, as far as known,
  in the Atlassian MCP server, so the
  default answer is "paste the URL of one of its filters or its JQL". `DURABLE_JIRA_DASHBOARD_TOOL` names one if
  your integration has it (payload `{cloudId, dashboardId}`, MCP style).
- The agent `BugAnalyst` ([`agentos-config/agents/BugAnalyst.yaml`](agentos-config/agents/BugAnalyst.yaml)) reads both
  forms of ticket: coday-durable log evidence, or what the CSM wrote (context, steps, expected / observed).

Tools granted to the `coday-durable` app in AgentOS (`agentos.apps.registrations`): `JIRA__*` in `rest` mode (integration
`JIRA`, see above); in `mcp` mode the Atlassian ones (integration `ATLASSIAN`): `searchJiraIssuesUsingJql`,
`transitionJiraIssue`, `getJiraIssue` (also lists the transitions, `expand: "transitions"`), `createJiraIssue`,
`addOrEditJiraIssueComment`, `getAccessibleAtlassianResources`. The watch owner must have a credential for the integration (see above).

API contract for the cockpit: the watch form accepts any pasted URL or query, the service finds the kind itself
(each adapter knows its own addresses: `SourceAdapter.recognizes`, Datadog tried first).

- `GET /api/durable/source-kinds` → kinds with an adapter: `{kind, label, profile, inspectHint, options, examples, actionFields}`
  (`examples` are sample pastes to show in the form).
- `POST /api/durable/detect` `{url}` → `{kind, label}`; `kind` and `label` are `null` when nothing recognises the text
  (never an error). Pure and cheap (no call to Datadog or Jira), made to be called while typing.
- `POST /api/durable/inspect` `{kind?, url, namespaceId}` → `{origin, sources, ignored}`. `kind` is optional: absent, it is
  detected from `url`; nothing recognised is a 400 "Unrecognised address: paste …" listing what can be pasted. The kind
  actually used is `origin.kind`: send it back as `kind` of the watch (`POST /watches`). An old client that sends the
  default `DATADOG_LOGS` with a pasted text only another kind recognises (a Jira URL) gets that kind.

## GitHub watches (issues and Actions runs)

**Status: written and covered by unit tests, never compiled, run or tried against a real AgentOS or api.github.com** (no shell was
available when it was written; see the checks listed at the end of this section). Two source kinds read GitHub and **only report on
Slack**:

| Kind | What it watches | What Slack is told |
|---|---|---|
| `GITHUB_ISSUES` | the issues a GitHub search matches (`repo:acme/app is:open label:bug`, an `.../issues?q=` address, or a repository URL followed by a search); pull requests are never watched | the readiness analysis of Jira tickets, for an issue: an incomplete one (what it lacks, once per version of its text, judged again when the text changes), a ready or new one, a baseline at the first sweep |
| `GITHUB_ACTIONS` | the workflow runs of a repository (`.../actions`, `.../actions/workflows/ci.yml?query=branch%3Amain`, or `actions repo:acme/app workflow:ci.yml branch:main`), optionally one workflow / branch / event / actor | a failure, once per attempt (run link, failing job); a success after a rerun, or every first-attempt success with `notifySuccess`; nothing for a run that is only running, cancelled or skipped |

**Modes.** `ALERT` only. `TICKET` and `FIX` are **explicitly rejected** (400, with the reason, at create, update, start and in
steering): the Factory `bug-fix` workflow reads a Jira ticket only (`ticket` is a Jira key, its agents call `JIRA__getIssue`), and
coday-durable never creates a Jira ticket, comments, reruns, cancels or dispatches anything for a GitHub item. Nothing is silently
downgraded. `GET /api/durable/source-kinds` says so (`modes: [ALERT]`, `modesNote`) and the cockpit offers nothing else.

**Semantics worth knowing.**

- A run is one item (`github-run:<owner>/<repo>#<run id>`); a rerun keeps the id and raises `run_attempt`, a new event of the same item.
  There is no cursor: every sweep reads the newest `DURABLE_GITHUB_MAX_RUNS` runs and reads by id the runs an earlier sweep saw still
  running that fell off that page.
- **Baseline** (default for a new watch): at the first sweep the runs already *finished* are recorded as `BASELINE` and never told; a
  run still *in progress* is followed, so it alerts when it later fails. Issues: all of them are `BASELINE`, no body is read.
- **A known running run that GitHub answers 404 for fails the sweep**, it is never taken for "gone": a 404 is a deleted run or an
  access the token lost. The item keeps its state and the next sweep asks again; if the run was deleted, mute its item in the cockpit.
- No repeated message: the event a run is in (`<attempt>:<conclusion>`) is compared with the one Slack was last told. It is
  at-least-once, not exactly-once: a crash between Slack's answer and the save can send one message twice.
- Issues over the per-sweep detail quota are **not** emitted: nothing about them advances (no hash, no verdict, no status) and they
  are read at the next sweep; the source is reported truncated and nothing is concluded as "gone" from a truncated read.
- Nothing is written to Jira for a GitHub issue, whatever the mode a stored watch carries (planner and executor both refuse).

**What you must provide (nothing here is done for you).**

1. **An external `GITHUB_TOKEN`.** coday-durable holds no GitHub token: AgentOS sends the `GITHUB_TOKEN` Auth Setting
   (`BEARER_TOKEN`) of the **watch owner** to `api.github.com`. It is a credential you create in AgentOS, not something the cockpit
   Connections page can create. Fine-grained token, repository permissions **Issues: read** and **Actions: read** (Metadata is implicit);
   a public repository needs no more. Without it, inspect and every sweep fail with a message that says what to check
   (`AUTH_MISSING` on the first call can also mean the AgentOS service does not yet turn a static `BEARER_TOKEN` into a credential).
2. **The `GITHUB_API` integration installed in the namespace** (spec and `GITHUB_API.yaml`, see below), namespace-wide.
3. **The app grant.** `agentos.apps.registrations` of AgentOS now grants `coday-durable` the seven reads the watches use
   (`searchIssues`, `getIssue`, `listIssueComments`, `listWorkflowRuns`, `listWorkflowRunsForWorkflow`, `getWorkflowRun`,
   `listWorkflowRunJobs`; no write exists). It is read at startup: **an AgentOS that is already running must be restarted**, and the
   integration config of the namespace must be reloaded (re-read or reinstalled) for the install to be seen. If the integration is not
   called `GITHUB_API`, set `AGENTOS_APP_CODAY_DURABLE_GITHUB=<name>` there **and** `DURABLE_GITHUB_INTEGRATION=<name>` here.
4. For a GitHub Enterprise Server, `DURABLE_GITHUB_WEB_HOSTS=github.com,ghe.acme.com` (addresses are parsed only, never fetched).

Cockpit: paste any GitHub address in the single field, its type is detected. A runs watch shows its filters (workflow, branch, event,
actor, `notifySuccess`) as fields, the Jira / Factory / storm / rules fields are hidden for GitHub, the mode list is the one the
service sends (ALERT, with its reason), and the Connections page shows the GitHub integration with the `GITHUB_TOKEN` note. Items link
to their GitHub issue or run.

The agent steering tools take GitHub addresses too (`inspect_source`, `propose_watch`, `options` for the run filters), see the skill
`coday-pilotage`.

**Not verified:** compilation of the Kotlin and Angular code, the unit tests, the loading of the spec / integration by a real AgentOS,
the static `BEARER_TOKEN` credential, the shape and size of the real GitHub answers after `keepPaths`, the rate limit of the search
(30 requests per minute). **Known limits:** a run rerun after it left the newest page is not seen again; editing an *existing* issue
comment moves neither `updated_at` nor the comment count, so it is only seen when something else about the issue changes; there is no
conditional request (ETag) yet.

### GitHub read-only through AgentOS (the integration and a direct read)

The `GITHUB_API` integration also lets an agent *look at* GitHub in a conversation (a list of issues, a build) at the moment it is
asked, with the user's token. That is a point-in-time read: it stores, schedules and tells nothing later; to be told, create a watch.

It is a *third*, separate thing next to the two existing ones: the `GITHUB` integration (the `gh` CLI through BASH, which is
what writes on GitHub) is untouched and is not replaced, and `GIT` (worktrees, PRs of Factory) is untouched.

| File | What |
|---|---|
| [`agentos-config/specs/github-readonly.yaml`](agentos-config/specs/github-readonly.yaml) | compact OpenAPI 3.0.3 of 13 GET operations of `api.github.com` (the full GitHub document is several MB) |
| [`agentos-config/integrations/GITHUB_API.yaml`](agentos-config/integrations/GITHUB_API.yaml) | `HTTP_API` integration `GITHUB_API`, `authSettingName: GITHUB_TOKEN`, `allowMutations: false`, headers `Accept: application/vnd.github+json` and `X-GitHub-Api-Version: 2022-11-28`, `keepPaths` per operation |
| [`agentos-config/agents/GithubRead.template.yaml`](agentos-config/agents/GithubRead.template.yaml) | additive grant to merge into an existing agent |
| [`agentos-config/skills/coday-pilotage/SKILL.md`](agentos-config/skills/coday-pilotage/SKILL.md) | section "GitHub: a point-in-time read is not surveillance" |
| `durable-service/src/test/.../web/GithubReadOnlyContractTest.kt` | spec / integration / template consistency |

Operations (tools `GITHUB_API__<operationId>`): issues `searchIssues` (`GET /search/issues`), `listRepoIssues`, `getIssue`,
`listIssueComments`; repository `getRepository`; Actions `listWorkflowRuns`, `listWorkflowRunsForWorkflow`, `getWorkflowRun`,
`listWorkflowRunJobs`, `getWorkflowJob`; optional `listPullRequests`, `getPullRequest`, `listCheckRunsForRef`. No create, edit,
comment, rerun, cancel, dispatch or merge. `per_page` is bounded to 1..100 and `page` is explicit. `listRepoIssues` returns pull
requests too: to list issues only, use `searchIssues` with `is:issue` (search returns at most 1000 results and is limited to 30
requests per minute).

Minimal setup (nothing is done for you):

1. Copy the spec to `<namespace configPath>/specs/` and `GITHUB_API.yaml` to `<namespace configPath>/integrations/` (the file path
   uses `{{NAMESPACE_CONFIG_PATH}}`; or create the integration in the admin UI with the document inlined). Namespace-wide, never user scope.
2. **Reuse the existing Auth Setting `GITHUB_TOKEN`** (`BEARER_TOKEN`); create no new secret. It is sent as
   `Authorization: Bearer` to `api.github.com`, so it must be a GitHub token. Least permissions: for a fine-grained token,
   repository permissions **Issues: read** and **Actions: read** (Metadata read is implicit); add **Pull requests: read** and
   **Checks: read** only if the three PR / checks tools are granted. Public repositories need no extra permission. A
   classic token needs `repo` (private) or nothing (public): prefer a fine-grained one. Whether a static `BEARER_TOKEN` yields a credential
   at all depends on the AgentOS service (see `StaticCredentialFactory` and `agentos/docs/http-api-integration.md`, Authentication):
   `AUTH_MISSING` on the first call means it does not yet.
3. Merge the `GITHUB_API` entry of the grant template under the `integrations:` map of the agent that should read GitHub, keeping
   everything it already has. Leave its `executionMode` as it is. The tools only read, so no confirmation is involved.
4. Optionally append `coday-pilotage` to that agent's `skillSelectors` (append, do not replace).
5. Check: the namespace description says `Integration GITHUB_API (HTTP_API): GitHub REST API (read-only subset) 2022-11-28 — 13 operations exposed (read-only)`; then ask the agent for the `getRepository` of one repository.

**Unattended / durable calls.** The GitHub watches above run without a user: their calls go through an AgentOS app tool call as the
watch owner, which needs the `coday-durable` registration of `agentos.apps.registrations` to grant the seven reads (it does, see
above; the `${AGENTOS_APP_CODAY_DURABLE_GITHUB:GITHUB_API}__<operation>` lines) and a `GITHUB_TOKEN` of the owner.

Possible later work for GitHub: conditional requests with ETag to spare the rate limit, a cursor on `updated` instead of a full read,
multiple repositories in one watch, and, if a Factory workflow ever reads a GitHub issue, a mode other than ALERT.

## Factory executions watches

**Status: written and covered by unit tests on an in-memory engine (`FactoryRunsSweepTest`, `FactoryScopesTest`, `FactorySteeringTest`); see the report of the change for what was actually compiled and run.
Never tried against a real Factory.** The kind `FACTORY_RUNS` watches every execution of one Factory namespace, **whoever launched it** (a
parent Run of any selector, a workflow started from AgentOS, by coday-durable or by hand), and **only reports on Slack**. Nothing is pasted: the Factory is the configured one (`FACTORY_URL`), an address is never taken from the user nor from data (the legacy word `factory` is still accepted as the stored text of the origin).

**Which workstreams a watch reads** (`actions.factoryScope`, read by `FactoryScopes`, the one rule at creation, start, every sweep and when failure evidence is read):

| Scope | Reads | Authorization |
|---|---|---|
| `ALL` (default of every new watch: cockpit, steering) | every **active** workstream of Factory's registry (`GET /api/factory/workstreams`) whose namespace the watch **owner** may read | per namespace, at every sweep |
| `WORKSTREAM` (optional filter `actions.factoryWorkstream`, steering `factoryWorkstream`) | the ONE workstream named (id, name or namespace id), if active, mapped to a valid namespace, unambiguous and readable by the owner | same |
| `NAMESPACE` (no scope stored: every watch created before scopes existed) | its ONE namespace (`actions.factoryNamespaceId`, else its own `namespaceId`), exactly as before | none new: **no registry read, no new refusal**, an edit never widens it |

**Authorization is never the Factory credential**: it is configured once for the service and lists the whole tenant of its token. What a watch may read is decided by the existing owner mechanism (`NamespaceAccess`: the server-side catalogue `DURABLE_AGENT_NAMESPACES`, then the AgentOS read of the owner; in the explicit local steering mode with no catalogue, the AgentOS read only, for the fixed local owner), namespace by namespace, and again at every sweep, so a revoked access stops the read. A watch with no identified owner reads no workstream (outside the explicit local mode); anything that cannot be confirmed (AgentOS or Factory down) is a refusal, never a grant. The failure analysis reads Factory with the namespace recorded on the **item** and only if the scope still permits it for the owner; otherwise nothing is read and the summary says so. The namespace that **hosts** the watch (`namespaceId`: its schedule, its Slack / Jira connections) is **not** what is read, and it is distinct from the optional workstream filter. Each item records its `namespace` and, for ALL / WORKSTREAM, its `workstream` (shown in the cockpit and on Slack).

Bounds, in addition to the ones below: `DURABLE_FACTORY_MAX_WORKSTREAMS` (100) workstreams are examined and `DURABLE_FACTORY_MAX_NAMESPACES` (20) namespaces read per sweep, in a ring ordered by namespace id that resumes after the last one examined (cursor kept in the source), so none starves; the per-sweep bounds of runs, detail reads and follow-ups below are shared between the namespaces of the sweep. What is left for the next turn is reported (warning and `truncatedSources`), never silent. One unreadable namespace of several is reported and the others are still read; if none can be read the sweep fails. A Factory executions watch has **no baseline by default**, and an explicit one on request (see [Baseline of Factory executions](#baseline-of-factory-executions-and-what-the-cockpit-shows-of-their-treatment)).

| What | Reported |
|---|---|
| an execution that **failed** | once, with the failing fragment or step when Factory says it |
| a **human wait** (an AgentOS question, a human interaction, a run escalation) that lasted `waitDelayMinutes` | once per question, with the question text |

`waitDelayMinutes` is the source option, 5, 10 or 15 (default **10**); another value is refused, never rounded. A new question is a new alert
with its own delay; an answer clears the wait and the delay of the next one starts over. A recovery (completed after a wait) is not an alert.

**Which date counts.** The duration of a wait is Factory's own date when there is one: `activeEscalation.openedAt` of a run, `waitingSince` of the
attempt that waits (an interaction or AgentOS question, which carry no date, take the one of the attempt of their step). When Factory gives
none, the time coday-durable **first observed** the wait is stored on the item and **never reset by a later sweep**; the message then says "for at
least N min (first observed at ...)" and never claims a date it does not have.

**What is an execution.** A parent Run (`factory-run:<namespace>:<runId>`, from `GET /api/factory/runs`) or a standalone workflow
(`factory-workflow:<namespace>:<id>`, from `GET .../workstream-service/workflows`). A workflow that is a fragment of a parent Run (its id is
listed in a Run, or has the `<runId>__f<n>` shape) is never an item of its own: the parent carries its failure and its waits, so a parent and its
child never alert twice, and a step merely blocked behind a failed or waiting step is not a wait of its own (only an attempt waiting for a
human, an open interaction or an unanswered question counts).

**Modes.** `ALERT` only (the one opt-in exception is the [failure analysis](#failure-analysis-of-a-failed-factory-execution) of a FAILED execution, off by default): `TICKET` and `FIX` are refused (400, with the reason) at create, update, start and in steering, and the executor never
performs anything but the Slack message for an item of this kind. coday-durable never starts, retries, answers, repairs or cancels anything in
Factory; the client behind it (`FactorySupervision`) only has read operations.

**Reads, bounds and honesty** (all on the configured `FACTORY_URL` and credential, one namespace at a time as the scope above decides, and every id that reaches a URL is validated):

- Factory has **no pagination** on these lists. Parent Runs are all returned (at most `DURABLE_FACTORY_MAX_RUNS_READ` are kept, unfinished first);
  workflows come from the facade `GET /api/factory/workstream-service/workflows` (the configured workstream), which answers 50 items by default
  and 200 at most and says `truncated`: the client always sends an explicit `limit` (at most 200) so that the default never applies silently
  (`FactoryClientRouteTest` pins the route and the limit). What was cut is reported in the sweep note and `truncatedSources`, never claimed exhaustive.
- An unreadable list **fails the sweep** (nothing advances). A truncated or partial read never makes an execution "gone" and never recovers
  one: a known active execution no list returned is read again by id, and a 404 or an `absent` answer (deleted, or the mapping or the access
  changed) keeps it as it was; only `removed` / `purged` closes it.
- The details of an execution (attempts, open human actions, AgentOS questions of **one** workflow) are only read when it is waiting, already
  tracked as waiting, or has just failed, at most `DURABLE_FACTORY_MAX_DETAIL_READS` per sweep; the others are left for the next sweep, least
  recently read first so that none starves. A detail that cannot be read neither raises nor clears a wait. **A partial snapshot is never used**:
  if any of the three lists says `truncated`, whether or not it shows a wait, nothing is decided and the item keeps its first-observed dates and
  its told markers. A parent Run with more than 3 waiting fragments is refused the same way (warning, item untouched) instead of being read
  from its first three.
- The workstream aggregated view of Factory (it only scans the last 50) is **not** used.

**Cockpit and steering.** The cockpit shows no address field for this kind: a new watch reads every workstream its owner may read, with an optional "Only this workstream" picker (the workstreams the user may read, `GET /api/durable/factory/workstreams`, a text field when it cannot be listed: the server checks what is typed anyway), the delay (5 / 10 / 15), and the failure response. A watch created before scopes existed shows its one namespace field and a note, and keeps it. The steering tools take `kind: FACTORY_RUNS` with no `url`, `options.waitDelayMinutes` and the optional `factoryWorkstream`; `destinationNamespaceId` is refused for this kind. The AgentOS namespace named (`namespaceId`) goes through the same server-side catalogue and AgentOS check as any namespace. Nothing is installed on the Factory side.

**Known limits.** Factory's run API does not say why a run failed (selector or loop bound), the message says so. **Parallel branches:** the
aggregate status of a workflow can say `running` while one branch waits for a human, and the workflow list carries no step statuses (only
`get_workflow` and the generic projection list do). A parent Run's list does show its fragments' statuses and its active escalation, so a waiting
fragment or an escalation is seen under a `running` Run. A standalone workflow whose status says `running` is **not** seen waiting until its
status says so; one already tracked as waiting is read again and is never cleared on the aggregate status alone. The watch therefore does not
claim to report every open question of every workflow. An attempt that waits with no question or interaction is identified by its attempt id and
its `waitingSince`, so a new waiting interval of the same attempt is a new wait. No date exists for an AgentOS
question nor an interaction: they take the date of the attempt of their step, else the first observation. At-least-once, not exactly-once
(a crash between Slack's answer and the save can send one message twice), like the GitHub runs.

## Baseline of Factory executions, and what the cockpit shows of their treatment

**Baseline.** A Factory executions watch has **no baseline by default**: every FAILED execution it finds is treated (alerted, or analysed when the watch asked for the
analysis). `rules.baseline: true` is an **explicit opt-in**, chosen when the watch is created: the failures that already exist are then recorded as history, silently, once
per Factory namespace. The exact policy:

| What | Policy |
|---|---|
| New watch (cockpit, API, steering) | `baseline` absent = `false`. An explicit `true` is honoured and stored; the steering preview says whether it is ON |
| Edit of a watch (cockpit or API) | an explicit value is honoured; an edit that does not mention it keeps the stored one. Changing it never takes a baseline again of a namespace the watch already read (see below). The steering `update_watch` and `update_watch_rules` tools do **not** change it: it is chosen at creation |
| Watch stored before this (any value) | **not migrated**: nothing in the service rewrites a stored watch. A stored `true` now means the opt-in, but only for a namespace the watch never read |
| First SUCCESSFUL read of a Factory namespace of a baseline watch | every FAILED execution (parent Run or workflow) the two lists return and no item knows is recorded as `BASELINE` in that same sweep: a snapshot, never spread over several sweeps (that would hide failures that appear meanwhile) |
| What a baseline item costs | local persistence only: no Slack message, no analysis, no AgentOS case, no Jira ticket, no detail read (`attempts`, evidence...), and it bypasses `durable.factory.max-runs`, `max-detail-reads` and `max-follow-ups` (no new setting). Only the list bounds (`max-runs-read`, `max-workflows`) limit what it sees |
| An item recorded as `BASELINE` | **history for good**: never read again, never alerted, never analysed, never recorded as an activity record, whatever Factory says of the execution afterwards (rerun, status change). There is no release mechanism |
| Running and waiting executions at the first read | **not** baselined: they are followed and treated normally (a human wait alerts after its delay, an execution that fails later is alerted or analysed) |
| A failure that appears after the first read of its namespace | a new failure: treated, whatever `baseline` says |
| Several namespaces (scope ALL) | every namespace has its own first read: one that joins the watch later, or is read in turn after the others (per-sweep bounds), is baselined when it is first read |
| A read that fails | initialises nothing: the namespace is baselined at its first SUCCESSFUL read |
| Where "already read" is kept | in the source cursor (`last\|seen`), including for one namespace and with baseline off. Enabling the option does not reset a namespace already read. Legacy watches already swept without a cursor are not baselined either |
| Interrupted snapshot | GATHER checkpoints the exact candidates and cursors before advancing the watch. Recovery reuses that checkpoint without reading Factory again. Before starting a later slot, the engine resumes an interrupted Factory baseline whose history has not finished TRIAGE; the next fresh check detects failures that appeared during the interruption |
| `GITHUB_ACTIONS`, Jira, GitHub issues, Datadog | **unchanged** (their baseline, their defaults) |

**Limits, said by the sweep and the steering preview.** Factory has no pagination and no date on its lists: nothing can tell a failure of last week from one of today.
When Factory or the read bound cuts a list, the baseline covers only the failures returned, an older one that was not listed may be treated when it shows up later, and the
sweep warns about it. It is a snapshot of a list, not a date guarantee. Recovery does not expand a checkpointed snapshot: an execution that fails during an interruption is handled at the next fresh check, not added to history. An item recorded as `BASELINE` stays history by its execution **id**, even if Factory later retries that workflow and it fails again: that suppression is intentional (permanent history). The analysis itself stays explicit: a watch in `ALERT_ONLY` stays in `ALERT_ONLY`.

**Treatment stage in the cockpit (a projection, not a new status).** The status of an item stays what the engine stores (`FAILED` = the execution failed in Factory).
For a Factory execution the watch page and the item page show, in its place, where the treatment is, computed from what is already stored (`itemProcessing` in
`apps/durable-cockpit/src/app/core/items.ts`): the `runEvent` / `runNotified` markers, the `failureDiagnosis` state, the workflow and the pull request.

| Shown | What the stored state says |
|---|---|
| Ready | a failure nobody treated (event `failed` not yet told), or an analysis queued behind a limit |
| Analysing | the architect works on it (`STARTING` / `ANALYSING`); a step that failed is shown as `last error`, never as a conclusion |
| Analysed | the diagnosis is in (`DIAGNOSED`). Slack not told yet, a Jira ticket that is pending, failed or unconfirmed are said next to it, never hidden by it |
| Analysis unavailable | the analysis could not be done (reason shown): **never** shown as Analysed |
| Alerted (no analysis) | the plain alert went (a watch that did not ask for the analysis) |
| Ticketed | a Jira ticket was **created** for the diagnosis (`ticket: CREATED`) |
| Factory running / PR in review | only when the item stores the proof: a workflow id for `FIXING`, a declared pull request URL for `IN_REVIEW`; the status alone shows nothing. Nothing starts a repair: those states exist for the items other flows already feed |
| (no stage) | an execution that is running, waiting for a human, completed, cancelled or removed, and a failure with no event to treat. A **completed** execution (status `RESOLVED`) is shown as "Completed" and **never** as a resolved or repaired failure: it only says that Factory reports the execution ended well, and nothing stores a confirmed repair. The stage filter of the watch page lists them with "No treatment" |
| History (not treated) | an item recorded as baseline (the failures that already existed when the watch first read its namespace): silent for good |

Dedupe is unchanged and is what guarantees a failure is treated once: the architect case, the Jira ticket and the Slack summary are keyed on the execution
(`FailureDiagnosisState`), and `runNotified = runEvent` is written only after Slack **accepted** the summary (or the plain alert). A Slack refusal is sent again at the
next sweep **without** a new analysis or a new ticket (`summarySent`, tested in `FailureDiagnosisSweepTest`).

**Possible later work, not implemented:** an optional, explicit and bounded automatic repair of a technical failure (a Factory run opened for a technical diagnosis,
with its own caps and a human review) would need its own source mode, caps and tests. Today a Factory executions watch starts, retries and repairs nothing in Factory.

## Failure analysis of a failed Factory execution

**Status: written, with unit and in-memory integration tests (`FailureDiagnosisSweepTest`, `FailureDiagnosisUnitTest`, `ArchitectAgentContractTest`, `FactorySteeringTest`, cockpit `failure.spec.ts`). Never compiled, never run, and never tried against a real AgentOS, Factory or Jira: it was written without a shell, and its last pass was a static read only (no build, no test run). Nothing below is a verified fact about a running system.**

A watch of Factory executions can, for a FAILED execution only, ask an architect agent why it failed. It is **off by default**: a watch stored before this existed reads `ALERT_ONLY` and behaves exactly as before (no analysis, no Jira write, no AgentOS call).

| `actions.failureAnalysis.response` | What a failed execution gets |
|---|---|
| `ALERT_ONLY` (default) | the plain Slack alert, nothing else |
| `DIAGNOSE` | an architect analysis, then one Slack summary. No Jira write |
| `DIAGNOSE_AND_TICKET` | as `DIAGNOSE`, and one Jira ticket (`jiraProjectKey`) only when the diagnosis is technical and cites evidence |

The watch stays in mode `ALERT` (it is the source action mode, and `TICKET` / `FIX` are still refused for this kind): the explicit failure policy is what allows the one technical Jira creation, through the diagnosis and nowhere else. Over the API / cockpit the fields are `actions.failureAnalysis.{response, architectAgent, jiraProjectKey}`; over the steering tools they are `failureResponse`, `architectAgent` and `failureJiraProjectKey`. Any other source kind refuses a response other than `ALERT_ONLY` (400).

`architectAgent` (or `DURABLE_DIAGNOSIS_ARCHITECT_AGENT`) is required by `DIAGNOSE` and `DIAGNOSE_AND_TICKET`; `jiraProjectKey` is required by `DIAGNOSE_AND_TICKET` and is **never defaulted** (a service default exists for the agent only). A watch lacking one is refused at start (`WatchService.start`, nothing is scheduled), listed in `missing` by the steering preview, and refused by the cockpit form. The agent name must match `[A-Za-z0-9_][A-Za-z0-9_-]{0,63}` and the project `[A-Z][A-Z0-9_]+`. Human waits keep their plain threshold alert whatever the setting, and so does a CI run.

**Sequence** (one sweep does every local step it can, and never waits for the architect: it reads the case again at the next sweep): bounded and scrubbed evidence is read from Factory (read-only calls) → the architect is asked in an **AgentOS case of its own, never a Factory workflow** → its JSON answer is checked by code → Jira (if asked and technical) → Slack. Each transition is saved on the item (`attributes.failureDiagnosis`), so a restart resumes where it was, and it advances even when the item is already `FAILED` and Factory no longer lists it.

**The architect.** [`agentos-config/agents/Architect.yaml`](agentos-config/agents/Architect.yaml): a SIMPLE agent that lists no tool and no delegation, and opts out (`[]`) of the three things AgentOS grants to an agent that does not name them: the case and namespace file exchanges (default-on, with write tools) and `QUERY_USER` (the platform `autoGrant` integration AgentOS seeds at startup when `AGENTOS_QUERY_USER_ENABLED_BY_DEFAULT` is true, the shipped value; the seeder only creates, it never deletes an existing one). The existing `Archay` is **not** used: it can create issues and pull requests, run git and delegate to writers.

**What can and cannot be enforced about "no tool" (read from `ToolResolverService` and `ExchangeToolGrantService`, not from a run).** AgentOS has no switch that makes an arbitrary agent tool-less. An agent gets the integrations it names, plus every integration with `autoGrant: true` in its scope that it does not opt out of by name, plus the default-on file exchanges. coday-durable therefore cannot enforce that the agent a watch names is read-only: before posting it only checks that the name is an **enabled** agent of the watch namespace, listed for the owner, **exact** and **not the prefix of another agent's name** (AgentOS resolves `@name` by prefix and falls back to the namespace default agent), and afterwards it refuses an answer whose `AgentSelectedEvent` names another agent. It never reads the agent's integrations. If you name `Archay` or any agent with tools, it will be used with its tools, and the evidence it reads is untrusted text. The guard is the file plus your deployment: `ArchitectAgentContractTest` pins the file (no tool, no delegation, the three opt-outs), but it **cannot see** the other `autoGrant` integrations of your deployment. By default AgentOS only lets `QUERY_USER` be auto-granted through its API (`agentos.integrations.auto-grantable-types`), but one defined in a YAML file under a namespace `configPath` bypasses that check, and an operator may have widened the list: check the integrations of the namespace and add `<NAME>: []` to the file for each one that has `autoGrant`. Whether the real AgentOS honours all of this was not run.

**Setup (nothing is done for you).**
1. Copy `Architect.yaml` to `<namespace configPath>/agents/` of the **watch namespace** (a filesystem agent is implicitly deployed and enabled; AgentOS caches that directory for 5 minutes), or create the same agent in the namespace and deploy it. Its `modelName: BIG` is a model alias that must exist in that namespace (the `aiProvider` line is not read by AgentOS). No other agent of the namespace may have a name starting with `Architect` (`Architect2` would make the name ambiguous: the analysis is then reported unavailable, nothing is posted).
2. The watch **owner** must be able to read the namespace and use the agent: every AgentOS call (list of agents, case creation, message, events, kill) runs as the owner (`X-External-User-Id`, like the scheduled prompt), so the case belongs to the owner.
3. Set the name on the watch (`architectAgent`) or once on the service (`DURABLE_DIAGNOSIS_ARCHITECT_AGENT`). For `DIAGNOSE_AND_TICKET`, set `jiraProjectKey` and have the owner's `JIRA_BASIC` credential (the same as for the other Jira writes, see [Jira through AgentOS](#jira-through-agentos-rest-api-v3)): the ticket is created as the owner through the existing `JIRA__searchIssues` / `JIRA__createIssue` app grant, nothing new to grant. Set `DURABLE_JIRA_SITE_URL` to get a link to the ticket in Slack.
4. The Factory side is read-only: `get_run`, attempts, blockers and evidence of the namespace the watch observes, with the configured `FACTORY_URL` credential.

**Configuration (`application.yml`, `durable.diagnosis.*`, defaults as shipped).** `DURABLE_DIAGNOSIS_ARCHITECT_AGENT` (blank), `_MAX_STARTS_PER_SWEEP` (2), `_MAX_IN_FLIGHT` (3), `_MAX_PER_DAY` (20, counted since 00:00 UTC from the stored states, so a restart does not reset it), `_TIMEOUT_MINUTES` (30), `_MAX_START_ATTEMPTS` (3), `_MESSAGE_SETTLE_MINUTES` (2), `_MAX_TICKET_ATTEMPTS` (3), `_TICKET_GRACE_MINUTES` (5), `_MAX_EVIDENCE_WORKFLOWS` (3). Same names and meaning as in the variable table above; the limits are per watch.

**Latency: everything advances at the pace of the sweeps, not of the clock.** The service has no timer of its own: the analysis is a step of the ACT phase, so it moves once per sweep of the watch (`schedule.everyMinutes`, 15 by default, cockpit choices 5 to 1440; one sweep per slot, and "Sweep now" is a sweep like the others). One sweep opens the case and posts the question; the answer is read by the **next** sweep at the earliest, and that same sweep checks it, creates the ticket and sends the summary. The first Slack summary of a failure therefore comes between one and two sweep intervals after the failure is first seen, plus the time the architect takes. Meanwhile Slack hears nothing about that failure (the plain alert is replaced by the summary), except one "queued" notice when a limit holds the analysis back. On top of the interval, AgentOS fires a ScheduledPrompt on a tick of 30 seconds (`agentos.prompt.scheduler.tick-interval-ms`, shipped 30000) and the Durablay agent must then run its LLM turn to call `run_log_sweep`, so each sweep starts some seconds to a minute after its slot, more when AgentOS is busy. Every delay of the configuration is a minimum, observed at the next sweep after it: the 30-minute timeout, the 2-minute wait before looking for an unconfirmed question and the 5-minute wait before searching an unconfirmed ticket again all round up to the next sweep, so with a 15-minute interval an unconfirmed Jira create is searched again 15 minutes later, and with an interval above 30 minutes the timeout is applied at the first sweep after the question. The retry counters (`max-*-attempts`) count sweeps too: three attempts at 15 minutes is 45 minutes.

**What the architect is told and what code does with its answer.**
- The evidence (numbered `E1`, `E2`...: failed attempts, blockers, evidence facts) is scrubbed of secrets, cut per line and in total (12 000 characters), and has its fences neutralised. It is presented as untrusted data, together with what is *not* known (a failed read, a cut list).
- The answer must be one JSON object: `classification` (`TECHNICAL` / `NON_TECHNICAL` / `UNCERTAIN`), `summary`, `cause`, `causeConfidence`, `remediation`, `evidenceRefs`. Anything else makes the analysis unavailable, never guessed.
- A `TECHNICAL` claim without a cited reference that exists in the evidence becomes `UNCERTAIN` and gets no ticket. A cause is *established* only when the architect says so, cites evidence **and** the evidence was complete; otherwise Slack and Jira call it a hypothesis. Every text is scrubbed, flattened, bounded, and escaped before Slack.

**What is guaranteed, and the exact limit of each guarantee.**
- *One architect case per failure*: its id is derived from the watch and the execution, and the creation tolerates a lost answer (a case already existing in another namespace is refused). *One question posted at most*: a marker is looked for first. A post whose outcome is unknown (timeout, 5xx) is **never sent again**: after `message-settle-minutes` its marker is looked for, a bounded number of times (`max-start-attempts`); if it never shows up the case is stopped and the analysis is reported unavailable. A duplicate turn is never risked, at the price of an analysis lost in that case. A post AgentOS refused with a 4xx is retried, bounded.
- *At most one Jira ticket per failure, as far as the label search and Jira's answers are reliable*: its label is searched before any create, and the state is saved as `UNCERTAIN` / "may exist" **before** the create is sent. After a create whose outcome is unknown, **no other create is ever sent, whatever the searches say**: Jira's index can lag, so an empty search proves nothing. The label is searched again after each `ticket-search-grace-minutes`, at most `max-ticket-attempts` times, then Slack says the ticket "may or may not exist" with its label, for manual reconciliation. A create Jira *refused* before creating anything is retried, bounded. This is not an exactly-once claim: a ticket whose creation was lost and never found is simply not created.
- *One Slack summary, at least once*, after the analysis and the ticket outcome, sent again until Slack accepts it (no new analysis, no new ticket); a crash between Slack's answer and the save can send it twice.
- *Never silent*: an unavailable or timed-out architect, a failed Jira, a held-back analysis each end in an explicit degraded Slack message that says nothing is concluded.
- *Bounded*: per sweep, in flight and per day, counted from the persisted states (a restart does not reset them). A held-back failure is announced once.
- *Never a Factory write*: the diagnosis service has no Factory client that can start, retry, answer or cancel; the Factory reads it uses are `get_run`, attempts, blockers and evidence.

**Not verified, to check first against the real services (see also the checklist in [`TEST-CHECKLIST.md`](TEST-CHECKLIST.md), step 12):** the `AgentSelectedEvent.agentName` and message `actor.role` fields of `GET /api/case-events/by-parentId/{id}` (read from the SDK source, not from a live answer); `enabled` on `GET /api/agent-configs/by-parentId/{id}`; `POST /api/cases` with a client-chosen `id` and `worktree: false`, and its 409 on a repeated id; the shape of Factory's `/evidence` answer (read as a list or `{items}`); that the case owner (`X-External-User-Id`) may use the architect; that the architect really ends up with no tool in your namespace; that the architect answers one JSON object (a model that wraps it in prose is still read, anything else makes the analysis unavailable); the lag of Jira's search index after a create (it sets `ticket-search-grace-minutes`).

**Live checks, in this order.** (1) Without any watch change, read the resolved definition of the architect in the namespace (`GET /api/agent-configs/{id}/definition?namespaceId=<ns>`, `tools` list; the id of a filesystem agent is the one `GET /api/agent-configs/by-parentId/<ns>` returns): it must show no tool that writes, and no `QUERY_USER__queryUser` / `case-exchange__*` / `namespace-exchange__*`; add the missing `[]` opt-outs otherwise. (2) A watch in `DIAGNOSE` on a namespace where one workflow is made to fail: one case titled "Failure analysis …", one `@Architect` message carrying `[durable-failure-analysis:<caseId>]`, one summary in Slack, nothing in Jira, no Factory write. (3) Several sweeps and a restart of the service: no second case, message, summary. (4) `DIAGNOSE_AND_TICKET`: one ticket with the three labels for a technical failure, none for a non-technical or uncertain one. (5) The failure paths: AgentOS down during the post, a Jira credential removed, Jira index lag, a limit of 1 per day.

## Ticket readiness, NEEDS_INFO and baseline (Jira)

A Jira watch no longer sends every ticket straight to a workflow. Three things, all driven by the watch's `rules`:

- **Readiness** (`rules.readiness`, `enabled` by default, needs a configured judge; without one, or with `enabled: false`, a
  ticket behaves exactly as in the section above). The new judge command `readiness` (v1, `resources/jev/readiness.json`)
  reads the summary, the description (ADF to text), the type, priority, components and labels of a ticket, all fenced as
  untrusted data, and checks the watch's **criteria** (`rules.readiness.criteria`: `id`, `description`, `required`). Defaults:
  `symptom`, `reproduction`, `location` (required), `expected`, `environment` (optional). Answer: `READY` (every required
  criterion present), `INCOMPLETE` (+ the ids it lacks) or `NOT_A_BUG`. Calls are in the judge ledger and count in the
  per-sweep budget.
- **`NEEDS_INFO`**: an `INCOMPLETE` ticket is open but never gets a workflow. coday-durable posts **one Jira comment** (in French,
  listing the missing criteria by their descriptions, signed "coday-durable", through `addComment` / `addOrEditJiraIssueComment`)
  and **one Slack message** ("ticket X incomplet: manque ...", with `<@notifyUser>`), each at most once per *content hash*
  (hash of summary + description, kept on the item: `contentHash`, `readinessHash`, `commentedHash`, `notifiedHash`). A
  `NEEDS_INFO` ticket is judged again **only when that hash changes**, never on Jira's `updated` (our own comment moves it).
  Completed: back to the normal path (workflow, caps, storm threshold, `onStart` transition) and the usual "detected" Slack
  message; still incomplete on another point: a new comment. In mode `ALERT` the comment is not posted (Slack only).
  A comment Jira refuses stalls the sweep and is planned again, without a second Slack message.
- **`NOT_A_BUG`**: the item is `MUTED` (`not a bug: <reason>`) and Slack is told once.
- **Baseline** (`rules.baseline`): on the first sweep of a watch (no sweep done, no item), every ticket already in the source is
  recorded as `BASELINE` (closed, never judged, never planned, stays so even if it leaves the source); only tickets that
  appear afterwards are treated. A watch created through the API gets `baseline: true` unless the input says otherwise (a Jira
  watch gets `false`: pointing a watch at a filter means wanting its tickets taken, and a watch whose `rules.statuses` names
  the statuses to take, e.g. `Ready`, never baselines them); a
  watch stored before the field existed has none and behaves as before.

Both the comment and the Slack message are done by code (`ActionKind.COMMENT_TICKET` / `NOTIFY`), never handed to the agent.
The cockpit shows the two new statuses (`Needs info`, `Baseline`); the criteria are edited through the API for now.

## Steering by the general Coday agent

The general Coday agent of a user steers coday-durable from the conversation: it inspects a Jira filter / Datadog
dashboard, previews a watch, creates it and activates it, and answers questions about what it found. coday-durable stays
a standalone surveillance service (Factory stays the standalone executor); this adds business operations as a **second, separate
AgentOS `HTTP_API` integration, `CODAY_DURABLE_STEERING`**, over the same contract (`openapi/durable-agent-http-api.yaml`). The existing
`CODAY_DURABLE` integration (scheduled Durablay) is **unchanged**: same six sweep operations, no personal credential bound.

| Tool (`CODAY_DURABLE_STEERING__…`) | Route | What it does |
|---|---|---|
| `inspect_source` | `POST /api/durable/steering/sources/inspect` | reads a Jira filter / dashboard URL, JQL or Datadog dashboard as the user; writes nothing |
| `propose_watch` | `POST /api/durable/steering/watches/propose` | resolved preview + `missing` list; **stores, schedules and writes nothing** |
| `create_watch` | `POST /api/durable/steering/watches` | stores the watch **PAUSED**; refused while required config is missing |
| `start_watch` | `POST /api/durable/steering/watches/{id}/start` | activates a watch never started; **does not resume one the user stopped** (409) |
| `update_watch_rules` | `POST /api/durable/steering/watches/{id}/rules` | only `minOccurrences`, `criticalScore`, `criticalServices`, `ignorePatterns`, `statuses`, `readinessEnabled`, `readinessCriteria` |
| `update_watch` | `POST /api/durable/steering/watches/{id}/settings` | the general settings: `name`, `everyMinutes`, `days`, `slackChannel`, `notifyUser`, `mode`, `destinationNamespaceId`, `jiraProjectKey`, transitions, caps (agent ceilings), failure analysis; checked like a creation, the AgentOS schedule follows. Never the sources, status, baseline or supervisor instructions |
| `get_feedback_quality` | `GET /api/durable/steering/watches/{id}/feedback-quality` | the Triage quality tab of a Slack feedback watch |
| `get_activity` | `GET /api/durable/steering/activity` | reads only: the Activity page figures (`from`, `to`, `weeks`), service-wide like the page, no run record one by one |
| `update_watch_feedback` | `POST /api/durable/steering/watches/{id}/feedback` | Slack feedback watches only: the feedback settings (`mode` OFF / SIMULATE / ON, `architectAgent`, `jiraProjectKey`, `bugWorkflowType`, `maxPerDay`, `triagers`, `holdMinutes`, `askAuthor`, `infoWaitHours`, `ackReaction`, `memoryIntegration`, `slackIntegration`, `instructions`: what to do with each message); also accepted as `feedback` by `propose_watch` / `create_watch` (a new Slack watch starts in SIMULATE, the preview). Never the supervisor instructions |
| `sweep_watch` | `POST /api/durable/steering/watches/{id}/sweeps` | runs one sweep of the caller's own watch now (a manual sweep, same pipeline and caps as "Analyse now" in the cockpit); one per slot |
| `list_watches`, `get_watch` | `GET …/watches[/{id}]` | the caller's own watches; `get_watch` adds `setup` (what is still to set up, with the fix) |
| `list_items`, `get_item` | `GET …/watches/{id}/items`, `GET …/items/{id}` | items, status history, a few bounded evidence excerpts |

**Not exposed, by design and pinned by tests:** delete, cancel, purge; the sources, the baseline and the supervisor instructions of a
watch; durable's Admin settings; mute. Those stay with
the user in the cockpit (`/durable/`) and in Factory.

`namespaceId` and `destinationNamespaceId` accept a namespace UUID or its exact name (case-insensitive), resolved among the namespaces AgentOS lets the
owner read, then checked like any id (an ambiguous name is refused). In mode `FIX` an omitted destination is the watch's own namespace, like in the cockpit.
`WatchRequest` / `RulesPatch` also take `statuses` and `readinessEnabled`.

The code: `pipeline/SteeringService.kt` (all the logic, reusing `WatchService`, the source adapters, the repositories),
`web/SteeringController.kt` (thin: credential → owner → service), `web/AgentCredentials.kt`, `agentos/NamespaceAccess.kt`.
`WatchService` gained `draft` (build without storing; `create` is `draft` + save) and `updateRules`; `SweepService` is untouched.

### Who is calling: the actual security model

- **No JWT, no token issuing, no scopes.** What exists is a *credential table*: `DURABLE_AGENT_CREDENTIALS=<owner>=<sha256 hex of the token>`
  entries. You generate one random token per user outside the service, put its SHA-256 here, and the token itself in
  that user's AgentOS Auth Setting `CODAY_DURABLE_STEERING_TOKEN` (type `BEARER_TOKEN`, **user scope**), used only by the
  `CODAY_DURABLE_STEERING` integration. The tokens do not expire (revoke = remove the entry, restart).
- **Two credentials, kept apart.** `DURABLE_API_TOKEN` is the *trusted service credential*: it protects the technical routes
  (`/api/durable/agent/**`, used by the scheduled Durablay) and the cockpit routes. A personal steering token is **never accepted
  by that filter**: it opens `/api/durable/steering/**` only, and gets 401 on every technical and cockpit route (tested, including
  `..` / `%2e%2e` / `;` tricks through the steering prefix, which the filter no longer exempts: only a strict `[A-Za-z0-9/_-]` path is).
  Conversely the service token is not a steering credential. This is the narrow separation chosen; the technical routes themselves
  still do not enforce per-owner ownership.
- **Caveat: with `DURABLE_API_TOKEN` blank (the default) the technical and cockpit routes are open to whoever reaches the port** (as
  before this work). The service logs a warning at startup when personal credentials are configured without it. Keep the service on
  loopback or behind an authenticating proxy, or set `DURABLE_API_TOKEN` (and then give the same token to the scheduled
  integration, see below).
- **The owner of a watch is the owner of the token**, never a field of a request. The identity headers the cockpit routes read
  (`X-External-User-Id`, `x-forwarded-email`) are not read by the steering controller, and the steering request types have no
  `owner`, `status` or `agentConfigId` property (tested by reflection); they ignore unknown JSON properties **explicitly**
  (`@JsonIgnoreProperties(ignoreUnknown = true)`). A test posts a body with such extra fields and checks that the stored watch's
  owner, status, actions and namespace are unchanged. What is *not* claimed: that the service's global Jackson configuration
  rejects or ignores unknown fields elsewhere. A watch or item of another owner answers **404**.
- **A namespace named by the model is never a grant.** Every namespace an agent names (where the watch lives, the Factory
  destination) must be in the **server-side per-owner catalogue** `DURABLE_AGENT_NAMESPACES` (`alice=ns1,ns2;bob=ns3`): an owner
  with no entry may use **no** namespace, and the service answers 403 before asking AgentOS anything (fail closed; tested). Only then
  is AgentOS asked, as the owner, `GET /api/apps/connections?namespaceId=` as a **second** check. The destination must be a UUID or a namespace name (resolved to its UUID)
  and, in mode `FIX`, defaults to the watch's namespace when omitted.
- **Exact limits of that AgentOS probe.** It proves only that AgentOS lets that user *read* the namespace (and only if AgentOS
  identifies the user from the forwarded header, which it does not in `local` mode). It does **not** prove the user may write there,
  start Factory runs or that the namespace is a destination the operator meant to offer: that is exactly what the catalogue is for.
  If AgentOS is unreachable the check fails (not a success). The catalogue is static configuration: nothing in this slice verifies
  that a listed namespace has a repository, the Bug* agents or a Factory workstream (Factory refuses the run later if not).
  Multi-tenant use is therefore only as safe as the operator's catalogue and AgentOS in `auth` mode behind an authenticating proxy.
- **Other limits.** A token leaked from AgentOS's credential store impersonates that user on the steering tools (read their watches,
  create watches within their catalogue, start never-started ones, change rules). A user can create watches that send Slack
  messages to any channel string they give: there is no Slack channel catalogue.
- **Existing scheduled integration, unchanged.** `CODAY_DURABLE.yaml` is back to what it was (six sweep operations, no
  `authSettingName` bound by default): nothing forces a personal token onto the scheduled Durablay. If you run with
  `DURABLE_API_TOKEN`, bind a `BEARER_TOKEN` Auth Setting holding **that service token** to `CODAY_DURABLE` (the commented line in the
  file), as before. Two config bindings therefore exist: `CODAY_DURABLE` + service token (scheduler), `CODAY_DURABLE_STEERING` +
  personal token (general agent).

### Setting it up (nothing here is done for you)

1. Generate a token per user: `openssl rand -hex 32`; its hash: `printf %s "$TOKEN" | shasum -a 256`.
   `DURABLE_AGENT_CREDENTIALS="alice@acme.com=<hash>,bob@acme.com=<hash>"` on the service. The owner string must be the user's
   id as AgentOS knows it (it is forwarded as the identity header when the service calls AgentOS for that owner).
   Then the catalogue, mandatory: `DURABLE_AGENT_NAMESPACES="alice@acme.com=<ns-id>,<ns-id>;bob@acme.com=<ns-id>"` (without it every
   steering call naming a namespace is refused).
2. Copy [`agentos-config/integrations/CODAY_DURABLE_STEERING.yaml`](agentos-config/integrations/CODAY_DURABLE_STEERING.yaml)
   to the namespace **in addition to** the existing `CODAY_DURABLE.yaml` (untouched), and create the user-scope Auth Setting
   `CODAY_DURABLE_STEERING_TOKEN` (`BEARER_TOKEN`) for each user.
3. Install the skills: copy [`agentos-config/skills/coday-pilotage/`](agentos-config/skills/coday-pilotage/SKILL.md) and
   [`agentos-config/skills/coday-durable-setup/`](agentos-config/skills/coday-durable-setup/SKILL.md) to
   `<namespace configPath>/skills/<name>/` (flat layout). `coday-durable-setup` sets a Slack feedback channel up end to end and lists
   what only the user can do (Slack scopes, app grants); it uses `AGENTOS_CONFIG` / `FACTORY_AUTHORING` when the agent has them.
4. Merge [`agentos-config/agents/CodayPilot.template.yaml`](agentos-config/agents/CodayPilot.template.yaml) into the general `Coday` agent of the
   personal namespace: `skillSelectors: [coday-pilotage, coday-durable-setup]` and the explicit tool allowlists (a skill grants no tool). Use the
   **advanced** execution mode so that `create_watch` / `start_watch` ask the user for confirmation. No existing agent was edited.
   `Durablay` keeps the sweep tools only and the template does not bind `CODAY_DURABLE` at all (both pinned by tests).
5. The service needs `DURABLE_AGENTOS_AGENT_CONFIG_ID` to start a watch, and the Slack / judge settings above.

### Local steering (no credentials, single-user dev only)

To try the steering tools on one machine, against an AgentOS and a Factory that both run in their own `local` security mode (no
token anywhere), you can switch the steering routes to an **explicit local mode**. Off by default; the secure mode above is
unchanged and remains what any shared or reachable deployment must use.

**Minimal setup (nothing else: no token, no JWT, no `DURABLE_AGENT_CREDENTIALS`, no `DURABLE_AGENT_NAMESPACES`, no Auth Setting):**

1. Start coday-durable with `bash durable/run-local.sh` (it now exports `DURABLE_LOCAL_STEERING=true`, `DURABLE_BIND_HOST=127.0.0.1`), or by
   hand: `DURABLE_LOCAL_STEERING=true ./gradlew :durable-service:bootRun`. **Restart coday-durable** (the flag is read at startup; the script
   also stops the Gradle daemon so a stale environment is not reused). The log must show `LOCAL STEERING is ON`.
2. In the AgentOS namespace, install [`CODAY_DURABLE_STEERING.local.yaml`](agentos-config/integrations/CODAY_DURABLE_STEERING.local.yaml)
   **instead of** `CODAY_DURABLE_STEERING.yaml` (same integration name, no `authSettingName`). The skill and the agent template are the same, ten
   tools, no cancel. AgentOS only reloads an integration config it re-reads: reinstall or refresh it, and start a new conversation.
3. Have the Coday web server proxy the cockpit with `DURABLE_URL=http://localhost:8142` (already set by `nx run web:dev-server`; for another
   launcher export it and **restart the Coday server**). Optional: the steering routes do not go through it.

How it behaves, and what it does not give:

- **Owner.** Fixed on the server: `DURABLE_LOCAL_OWNER`, else the OS user running coday-durable (which is the user AgentOS and Factory see in
  their `local` mode; leave it blank unless you know why). It is never read from a header, the body or the model: a request that carries an
  `X-External-User-Id` / `x-forwarded-email` header is refused (403), not believed. An `Authorization` header is ignored.
- **Accepted callers.** Only a request whose socket peer is a loopback address, addressed to a loopback `Host` (`localhost`, `127.0.0.1`,
  `[::1]`: the HTTP_API integration must use `localhost`, as the local yaml does), on a plain steering path, with no proxy header
  (`X-Forwarded-*`, `Forwarded`, `X-Real-IP`, `Via`, `Cf-Access-Jwt-Assertion`) and no browser header (`Origin`, `Sec-Fetch-Site`). Anything
  else is 403. The service **refuses to start** with the mode on if it is not bound to loopback (`DURABLE_BIND_HOST`), or if
  `DURABLE_AGENT_CREDENTIALS` is also set.
- **Loopback is not LAN-proof when a relay exists.** The check is on the connection that reaches the service. A reverse proxy, SSH tunnel or port
  forward on this machine that connects from 127.0.0.1 and adds no forwarding header looks like a local client: nothing in coday-durable can
  tell. Coday's web server is such a relay for the cockpit (`/api/durable/**` is forwarded from loopback), so it **never forwards** a steering
  route: `durable-proxy.ts` answers 404, now on the decoded and normalised path too (`/api/durable/%73teering/…`, `…/x/%2e%2e/steering/…`).
  Steering is therefore not newly exposed through the web proxy. If you add your own relay in front of coday-durable, do not enable this mode.
- **Namespaces.** No allowlist is needed. If `DURABLE_AGENT_NAMESPACES` is empty the catalogue step is skipped and the namespace is still
  checked through AgentOS (`GET /api/apps/connections?namespaceId=` answers 403/404 for a namespace that does not exist or cannot be read; an
  unreachable AgentOS fails the call). If a catalogue is set it is enforced as before. In AgentOS `local` mode that probe answers for the OS
  user, whatever the forwarded owner. For a Factory destination (`destinationNamespaceId`) the probe proves AgentOS can read it, not that Factory
  has a workstream mapped to it or that it has a repository: Factory refuses the run later in that case, and its own namespace check is stricter
  than ours (RFC UUID, version 1–8).
- **No multi-user guarantee.** Every caller from this machine is the one local owner and sees every watch of that owner. There is no
  isolation between users, and no protection against another process on the same machine.
- **Outbound.** coday-durable sends no `Authorization` to AgentOS or Factory while `DURABLE_AGENTOS_BEARER_TOKEN` / `DURABLE_FACTORY_BEARER_TOKEN`
  are blank (their defaults); setting them still works for an `auth` deployment. Factory in `local` mode ignores headers and refuses a system
  account (`root`, `daemon`…): run it under a personal user.
- **Technical and cockpit routes are untouched** by the mode: `DURABLE_API_TOKEN` still protects them, and a steering path with a dot segment or
  encoding is never treated as a steering route.

### Behaviour of the preview

`propose_watch` resolves everything create would store and returns `missing` (Slack channel; the
Jira project for log sources in mode `TICKET` / `FIX`; at least one enabled source) and `warnings` (no judge, no Slack token, baseline off,
caps of `FIX`). It reads the source (a JQL costs no call; a filter URL is parsed; a Datadog dashboard is fetched) but writes nothing.
**There is no readiness dry run**: `readinessDryRun.supported=false`, tickets are first judged at the first sweeps after activation. The
skill tells the agent not to claim otherwise.

### Routing: `/durable`

Done like `/factory`, minus what would couple the services: `apps/server/src/lib/durable-proxy.ts` proxies `/api/durable/**` (same
identity hook as the Factory; the agent routes `steering`, `agent`, `openapi` are **not** forwarded, they answer 404 on the web server:
AgentOS reaches them directly) and, in production, the cockpit pages and deep links under `/durable/**` to the service, which embeds the
built cockpit. coday-durable is **external only**: set `DURABLE_URL` (e.g. `http://localhost:8142`) on the Coday web server; without it
`/durable` answers `404 coday-durable is not configured: set DURABLE_URL`. Coday does not start, download or package it, and the npx
`coday-web` bundle does not contain the cockpit. Dev (`nx run web:serve:dev`): the `web:dev-server` target carries
`DURABLE_URL=http://localhost:8142` and `web:serve:dev` also serves `durable-cockpit` (4310, `DURABLE_COCKPIT_PORT`); `/durable` goes to that dev
server **only when `DURABLE_URL` is set**. `server:serve` (used by `pnpm web:dev` = client + server) does **not** set `DURABLE_URL`, since
that setup starts no durable cockpit: `/durable` answers the 404 above there. No new Nx target was added (`durable-cockpit:serve` already
existed); no new listening port or bind address in Coday (the Kotlin service keeps its own default `127.0.0.1:8142`). The Kotlin service
itself is **not** started by any Coday target (`bash durable/run-local.sh`).

### Status (what was and was not verified)

| Piece | Written | Compiled | Tests run |
|---|---|---|---|
| Steering service / controller / credentials / namespace catalogue + AgentOS probe / `WatchService.draft`+`updateRules` / filter separation | yes | **no** | **no** |
| OpenAPI contract, `CODAY_DURABLE.yaml` (back to sweep-only), new `CODAY_DURABLE_STEERING.yaml`, skill, agent template | yes | n/a | contract tests written, **not run** |
| Kotlin tests: `SteeringServiceTest`, `SteeringControllerTest` (MockMvc), `AgentCredentialsTest` + `ApiTokenFilterTest` (personal token denied on technical / cockpit routes, scheduler compatibility), `NamespaceAccessTest`, `SteeringContractTest` | yes | **no** | **no** |
| `durable-proxy.ts`, `web-server.ts`, their Jest specs | yes | **no** | **no** |
| Local steering mode: `LocalSteering`, `SteeringIdentity`, `OwnerNamespaceAccess` local branch, `CODAY_DURABLE_STEERING.local.yaml`, `run-local.sh`, encoded-path hardening of `durable-proxy.ts` | yes | **no** | **no** (see the session report) |
| Against a real AgentOS (HTTP_API loading of the two integrations, `BEARER_TOKEN` setting, skill discovery, namespace probe) | no | | **no** |

The readiness / Jira / baseline code this builds on was itself never compiled before this work (see "Ticket readiness").

## Supervisor case renewal (context growth)

**Status: written with tests (`SupervisorRotationTest`, `AgentOsCasesMappingTest`, `Neo4jStoresIntegrationTest`); the Gradle tool available when this was written could not build `durable/` (a separate build), so nothing was compiled or run: run `cd durable && ./gradlew :durable-service:test` first.**

The supervisor's AgentOS case only grows. When the last agent run of the case (`AgentFinishedEvent.contextTokens / contextWindow`) used at least `durable.supervisor.rotation.context-ratio` (default **0.6**, `DURABLE_SUPERVISOR_ROTATION_CONTEXT_RATIO`, `0` disables), the next post goes to a **new sub-case** (same parent, namespace and owner, deterministic id per generation) whose first message is a deterministic handoff followed by the message itself. The old case is neither modified nor killed. When NO event of the case carries the metrics, `fallback-max-events` (default 1000, never above 1500: AgentOS lets durable read 2000) applies instead.

- **State**: node `DurableSupervisorCase` (one per base case = the legacy deterministic id, generation 0), updated by compare-and-set. `resolveTarget` and `feed` only read it.
- **Never renewed** while the last status is `RUNNING` or `PENDING`, while a question, confirmation or configuration plan is open, or when the events cannot be read. Human answers go to the case where their question lives.
- **Handoff** (no LLM, bounded by `brief-items-chars` / `brief-human-chars`): the open items with the decisions stored on them (the watch and items stay the authority), the latest human messages and answers verbatim (newest kept first, shown oldest first, each cut at 700 characters), and the chain of previous case ids. It says what was omitted and that the quoted text is data, not a new instruction, and tells the agent to read the previous cases with CASE `ReadCase` before assuming an earlier request is done. It does **not** claim to know which requests are still open. Earlier handoffs are not copied as user messages (a marker identifies them).
- **Failures**: the post is written ahead (`pending`, with the exact text). A post AgentOS refused clears it and is retried at the next message. A post whose outcome is unknown is **never repeated**: its marker `[durable-handoff:<base>:<n>]` is looked for in the new case; until it is found, every message, sweep wakeup and failure notice that would post to the supervisor fails explicitly ("not confirmed yet") and posts nothing, restarts included. The pointer moves only when the post is confirmed or its marker found.
- **Limits**: the lock per base case and the compare-and-set protect ONE coday-durable instance (embedded Neo4j, the shipped setup); nothing here is distributed-safe. A pending renewal whose post really was lost stays blocked until its marker appears: there is no automatic abandon (clear `pending` on the node by hand after checking the new case). Excerpts beyond the budget are left out and said so; at most the last 2000 events of the old case are read. The cockpit does not list previous cases (their ids are in the handoff); `SupervisorFeedView.caseId` is the current one.

### Messages that carry what changed (context economy)

Renewal handles a case that grew; this keeps it from growing fast. Every message durable posts to a supervisor case (sweep wakeup, failure notice,
a line typed in the drawer) is composed for what **that case** was already told (`SupervisorBriefing`, tests `SupervisorBriefingTest` and
`RunSequencingTest`), the way the Cloudroom Director pings with deltas:

- **Items**: one line per followed item (open, or failed), the same line in every kind of message. The first message of a case lists them
  (at most 15, then "… and N more: call `list_items`"); the next ones only say `+` new, `~` changed (the whole new line), `- … no longer followed`,
  or one line "unchanged since your last message".
- **Owner instructions**: whole the first time, again when they change, otherwise one line "unchanged (given earlier in this case)"; their
  removal is said. The steering tools list is given once per case. The closing safety rule of a wakeup and the SAME CAUSE rule of a failure are
  in every message.
- **Safety net**: the memory is per case id and in memory on purpose. A new case (renewal), a restart, a post whose outcome is unknown, and one
  message in five (`FULL_EVERY`) get the complete state again. Failure notices are de-duplicated on `failed-<workflowId>` (their text now varies).
- Answers to an agent question and confirmations stay as typed: they carry no state.

## Not done yet

- Everything under [Steering by the general Coday agent](#steering-by-the-general-coday-agent) has been written and
  **never compiled, run or tested against a real AgentOS** (no command could be executed when it was written): see its
  *Status* table.
- An end-to-end run with real AgentOS, Factory, Jira, GitHub and Slack. For Jira in `rest` mode, to check: the
  spec / `HTTP_API` integration loading, Basic auth with the per-user `JIRA_BASIC` setting, the `JIRA__*` payloads above,
  ADF acceptance by `createIssue`, the `searchIssues` answer after `keepPaths`. In `mcp` mode the tool names and payloads
  are verified against the live Atlassian MCP server; not checked live: the `transitions` array of `getJiraIssue` with
  `expand: "transitions"`, and the answers of `createJiraIssue` / `transitionJiraIssue`.
- Runtime module toggle: `GET /api/durable/module` is the manifest a future Coday module registry can use.
