# Code-step workspace binding and build verification (#1684)

## Outcome transitions (unreleased, validation pending)

Integration review: projection `stepExecutions[].status` uses the lower-case workflow
vocabulary: pending, ready, running, waiting_human, blocked, completed, failed,
cancelled, needs_research, skipped. It is NOT the durable agent-attempt enum
(succeeded/indeterminate/interrupted/etc.). `correction.status` is active,
waiting_human or completed. Cycle 0 is initial work; counters are per replay region.
`startedAt`/`completedAt` are ISO UTC strings; never inherit another execution's window.
SKIPPED has completion time but no fabricated start. `attemptId` refers to the latest
agent attempt bound to that execution; question/research predecessor attempts remain
in the attempts API, not separate ledger executions. `resultEvidenceId` and evidence
facts.executionId support exact history selection. The current step projection also
carries executionId so evidence enrichment must not resurrect old success/timestamps.

The existing GET workflow projection carries the ledger/correction inside `projection`;
GET attempts remains agent-only. No new write endpoint is introduced. The generated
factory-openapi.yaml intentionally still describes map-shaped projection/definition
payloads: it is not a generated copy of factory-authoring-http-api.yaml. The latter is
packaged directly by processResources and served verbatim. No controller DTO changed;
regeneration/check-openapi-spec has NOT been executed, so synchronization is a static
assessment, not a passing generated-spec check. UI must disable FAIL return for code
and human steps. Backend validation remains authoritative for partial decision regions,
overlapping regions, inconsistent budgets and branch setup; the UI's early validator
need not claim a composition is execution-ready.

`outcomeTransitions` is opt-in per step: `pass: {action: continue|activate, target?}`,
`fail: {action: block|return, target?, maxCycles?}` and `needsResearch: {action: block|return, target?, maxCycles?}`.
Destination is mandatory only for activate/return. PASS activate names a direct nonconditional successor and is initially
redundant with DAG activation: all other successors and all AND prerequisites remain.
It cannot replace a decision, skip work or bypass an approval. Return is restricted to
agent steps with a finalized accepted structured FAIL, human steps for a reviewer Reject (#2116) and the
`github-pr-checks` code step for a real red CI verdict. Technical termination, timeout,
indeterminate state, validator-rejected PASS and any other code failure do not
consume correction budget. Other code return declarations are rejected, not ignored.

Human checkpoints (#2116): a `human` step may declare `checkpoint: {approve?: {label?, comment?}, reject?: {label?, comment?}}`
(`comment` is `none|optional|required`, default `optional`; `label` is 1-64 characters, default Approve/Reject). It is
emitted only when declared, so existing definition hashes are byte-identical, and it is refused on any non-human step.
`CapabilityExecutionService.recordHuman` copies the resolved rules into the interaction payload, so a running gate keeps the
rules it opened with, and adds a bounded `submission` (accepted summary and markdown artifacts of each direct predecessor,
plus the gate's mission). `WorkflowService.replyInteraction` enforces the rules (`COMMENT_REQUIRED` /
`COMMENT_NOT_ALLOWED`, both 400), refuses an answered gate with a 409, saves the plain-text comment on the `human-decision`
evidence (`facts.comment`, with the historical `decisionTextHash`) and on the interaction `response`, then queues the resume
through `SessionRunSubmissionService` (`checkpoint-resume:<interactionId>`) in the same transaction and returns: the HTTP
reply never waits for the next step. While the gate is closed but its step is still `waiting_human`, `workflowActions`
exposes a read-only `PROCESSING_HUMAN_DECISION` blocker (and no `reply` action); a resume that died shows as
`ATTEMPT_FAILED` / `CHECKPOINT_RESUME_FAILED` instead. A human step declaring `fail.return` turns a Reject into a send-back:
`OutcomeTransitionService.humanTrigger` (key `human:<interactionId>`) replays the target region with the comment in
`correctionContext`, and the repository-neutral instruction asks the agent to address the feedback and update its work.

`needsResearch` (#1929): Factory no longer spawns an implicit `Searcher` agent when a step ends with an accepted
`NEEDS_RESEARCH` result (`NeedsResearchRouter.route` and its hardcoded `<stepId>--searcher` step are removed). The
append-only `needs-research` proof is always preserved (`NeedsResearchRouter.preserveProof`) and the step is parked in
`needs_research`. Without `needsResearch.return` it waits for the governed human `resume_research`; with
`needsResearch.return` (agent steps only, code and human steps are rejected with `return_requires_agent_result`) the
sequencer replays the target scope like a `fail.return`, sharing the same ledger, `correctionContext` and region
`maxCycles` budget, and escalates to `waiting_human` (`correction_exhausted`) when the budget is spent. `resume_research`
is then not advertised for that step, and a `AGENT_NEEDS_RESEARCH` attempt pinned to a previous execution is not a
`NEEDS_RESEARCH` blocker. Omitting `needsResearch` leaves the canonical definition hash unchanged.

`OutcomeReplayPlan` validates self/ancestor returns, target plus all descendants,
complete decision regions (or rejection), and rejects distinct overlapping regions,
inconsistent budgets and branch initialization in replay. Default budget is two NEW
correction cycles after initial execution, bounded to 1–10. Counts are persisted per
region so failures at different steps cannot reset a shared budget. At exhaustion a
correction_exhausted interaction offers a human decision: extend by one cycle with optional
guidance, recheck CI when applicable, or stop the run. There is no automatic reset.
Legacy retry does not reopen an outcome run.

`OutcomeTransitionService` stores `stepExecutions`, `correction`, decision deduplication,
context and region counters in the existing instance/projection aggregate. Current
step-state payloads carry execution identity; previous execution entries remain in the
ledger. A short transaction combines decision, reset, instance revision CAS, audit and
outbox wakeup. Agent successors get fresh capability/result IDs and frozen envelopes;
question/research successors remain within their execution. New code executions use
new oracle idempotency keys. Human checkpoints carry execution identity and stale
answers are refused. Replay clears timing/activation and historical PASS handoffs are
filtered by exact execution ID. Review FAIL, reports, workspace/HEAD/branch proofs and
relations are carried in correctionContext; missing HEAD/PR provenance is not invented.
This is a context handoff, NOT an authoritative remote PR/HEAD drift validator. Existing
worktree adoption/occupancy protections still apply; no branch/PR initialization is
performed by the router. Definitions and historical runs are never migrated.

Parent-Run fragments with outcomeTransitions are explicitly refused during initialization
(`OUTCOME_PARENT_FRAGMENT_UNSUPPORTED`). Their selectors still classify broad terminal
fragment failures; enabling local correction without a parent terminal-failure contract
could trigger a second correction on technical failure. Supporting opted-in parent
fragments and human in-place continuation is NOT completed by this patch. Legacy parent
fragments without the new field retain their existing behavior. This is an incomplete
implementation of the full requested scope, not release-ready support for both engines.

Runtime concurrency remains subject to the existing embedded single-process scheduler
contract. Execution-generation checks, step revision claims and aggregate CAS add
fences, but this is NOT a multi-node scheduler certification. Uncertain code execution
is not automatically rerun after restart. Pending/running code reconciliation and
full process-kill/concurrent-writer integration coverage remain release blockers.
The history ledger currently records scheduler execution windows, not an independent
append-only Neo4j execution-node aggregate; operational growth/retention is unchanged.

No shell tool was available: none of the new tests has been compiled or executed.
Required checks include OutcomeTransitionsTest, OutcomeTransitionServiceTest,
OutcomeTransitionPersistenceIntegrationTest, existing ConditionalRoutingIntegrationTest,
SessionSequencerIntegrationTest, WorkflowTerminalGovernanceTest, durable bridge,
research/question resumption and parent-run suites, then factory-service build/OpenAPI.
The authoring source OpenAPI and skill describe the standalone contract (parent fragments
are refused at execution initialization); the generic generated
HTTP spec uses map payloads and has no new controller DTO to regenerate in this patch.


## External polling and CI checks (WZ-36393)

New non-terminal step status `waiting_external` (never sealed as failed or completed; the run is shown active).
A code capability (`github-pr-checks`) or an agent (`status: IN_PROGRESS`, attempt closed `indeterminate` with
`failureCode=AGENT_IN_PROGRESS`) reports "still pending"; `SessionRunService` stores the poll state under the step
payload `poll` (`executionId`, `firstPollStartedAt`, `lastPollAt`, `nextPollAt`, `deadlineAt`, `pollCount`,
`intervalSeconds`, `reason`) and requests the delayed continuation wake (outbox property `wakeNotBefore`) IN THE SAME
transaction as the park (`OutboxDrainService.scheduleWakeInCurrentTransaction`, propagation MANDATORY): a step is
`waiting_external` if and only if its delayed wake exists. If the wake cannot be requested the park is rolled back and
the step fails loudly with evidence code `EXTERNAL_WAIT_SCHEDULING_FAILED` (technical failure, no return, no budget).
The end-of-run `scheduleWake` only re-asserts the same wake idempotently. No worker thread is held while waiting.
Defaults: `factory.polling.default-interval-seconds=60` (clamped to 30–300) and `max-wait-seconds=1800`, measured per step execution; a correction replay starts a fresh window.
After the window the step fails with evidence code `POLL_TIMEOUT_EXCEEDED`; this is a technical failure, never
eligible for `fail.return`, and polls never consume `maxCycles`.

Safety net: `ExternalWaitSweeper` (same condition as the outbox drain worker, every `factory.polling.sweep-interval-ms`,
default 60 s) reads the steps parked in `waiting_external`. A step whose `nextPollAt` (or `deadlineAt`) is overdue by more
than `factory.polling.sweep-grace-seconds` (default 120) and whose continuation is absent, `dead`, `dispatched` or pending
later than the step expects is re-woken (logged at `warn`). A Factory restart or a continuation that died therefore ends
the step by its deadline plus the sweep interval plus the grace (about 33 min), never leaves it parked for ever.
The sweeper only re-arms the wake; the sequencer still decides poll or `POLL_TIMEOUT_EXCEEDED`.

`github-pr-checks` calls no LLM and spawns no process. It reads the `origin` remote and the attached branch from the
run worktree, finds the open PR through the GitHub REST API (token chain below, optional
`factory.ci.github.repository` fallback) and evaluates the check runs and commit statuses of the PR head SHA. Pending
when a check is not completed, no check exists yet, the worktree HEAD is not the PR head (`CI_HEAD_NOT_PUSHED`) or
GitHub answers 5xx/429/network errors. A draft PR is refused (`CI_PR_IS_DRAFT`): `validate.yml` skips every job on
drafts. A red verdict records `ci-checks` evidence (`verdict=failed`, failed checks with redacted log tails) bound to the
current `executionId`; only that evidence lets the `github-pr-checks` step use `outcomeTransitions.fail.return`.

Verdict rules: the latest run of each check name counts (a rerun replaces an older run). Red: `failure`, `timed_out`,
`startup_failure`, commit status `failure`/`error`. `cancelled`, `stale` and `action_required` are NOT a verdict: the step keeps
polling (`CI_CHECKS_NOT_CONCLUSIVE`) so a rerun or a push can settle it, otherwise it ends with `POLL_TIMEOUT_EXCEEDED`.
Green: `success`, `neutral`, `skipped`, status `success`. HTTP 403/429 rate limits are transient and honour `Retry-After` /
`x-ratelimit-reset` (clamped to 30–300 s); any other 401/403/404 is a refusal (`CI_GITHUB_REFUSED`). The step is read-only: it
does not take the worktree occupancy (a writer holding it never fails a poll).

GitHub credential resolution: Run -> Workstream -> GitHub key. The Factory Admin page manages named GitHub keys (token stored
encrypted in the Factory database, never returned by the API); a key can serve several workstreams, a workstream has at most one
key (a change of key is an explicit transfer). At every poll `github-pr-checks` reads the key assigned to the workstream of the run
(`GitHubCredentialResolver`, no cache), so a replaced token serves the next poll of every workstream using it. There is no global
or implicit fallback: `FACTORY_GITHUB_TOKEN`, `GITHUB_TOKEN`, `GH_TOKEN` and `gh auth token` are NOT read any more (a startup WARN
names an ignored variable). A workstream without key (never assigned, unassigned or its key deleted) is refused with
`CI_GITHUB_KEY_MISSING`, a key whose token cannot be decrypted (server `FACTORY_ENCRYPTION_KEY` changed) with
`CI_GITHUB_KEY_UNREADABLE`, and a key GitHub rejects (401/403/404) with `CI_GITHUB_REFUSED` naming the key; no other key is ever
tried. The legacy single token is migrated once, at startup, into a key `Historique` per organization assigned to its active and
paused workstreams (idempotent, existing assignments are never overwritten). The resolved token is never logged or printed.

Token confinement: the key's token is sent only to URLs with the scheme, host, port and path prefix of
`factory.ci.github.api-base-url`; a `Link` header or any other absolute URL outside it is refused without a request
(`CI_GITHUB_UNTRUSTED_URL`). The pre-signed log redirect never receives the token and must be https. `GitHubCredential.toString()`
redacts the token. `factory.ci.github.allowed-repositories` (comma separated `owner/repo`, case-insensitive) restricts the
repositories the keys may be used for (`CI_REPOSITORY_NOT_ALLOWED`); when it is empty and `repository` is set, `repository` is the
only allowed one; when both are empty the repository resolved from the worktree `origin` is not restricted (unchanged behaviour,
set the allow-list in shared deployments). Job logs are streamed into a bounded ring buffer (`max-log-download-bytes`, default
20 MiB; `log-excerpt-bytes` kept), cut at a line boundary and redacted afterwards by the shared `SecretRedaction`
(`factory-verification-core`), within `poll-budget-ms` per poll.

Verification: the checks run by the CI of the pull request (`validate.yml`): `OutboxDelayedWakeIntegrationTest`,
`ExternalWaitSweeperTest`, `ExternalPollingSessionTest`, `OutcomeTransitionCiTest`, `PullRequestChecksCapabilityTest`,
`GitHubChecksClientTest`, `GitHubKeyResolutionIntegrationTest`, `GitHubKeyServiceIntegrationTest`, `GitHubKeyMigrationIntegrationTest`,
`GitHubKeyAdminControllerHttpTest`, `CapabilityExecutionInProgressTest`, `SecretRedactionTest`, the cockpit `mappers.spec.ts`. The restart
and lost-wake cases are covered by `ExternalWaitSweeperTest` and by the atomic park in `ExternalPollingSessionTest`. Not verified:
a run against a real GitHub PR, and a real Factory process restart while a step is `waiting_external`.

## PR conflicts and required approvals (WZ-36790)

`github-pr-checks` also reads the mergeability and the required approvals of the pull request. Mergeability: REST
`GET /repos/{o}/{r}/pulls/{n}` (`mergeable`, `mergeable_state`, head/base refs and SHAs; the read also makes GitHub recompute the
state, so every poll re-observes the base branch). Approvals: GraphQL `pullRequest.reviewDecision` (`APPROVED`,
`CHANGES_REQUESTED`, `REVIEW_REQUIRED`, or null when no review is required), read only when it can decide. The GraphQL URL is derived
from `factory.ci.github.api-base-url` (`/api/v3` -> `/api/graphql`, otherwise `<base>/graphql`); the token is sent only there and to
the REST base. A GraphQL error is never read as "no review required": missing permission is refused (`CI_GITHUB_REFUSED`), anything
else is transient.

Decision (in this order, after the merged / draft / head-not-pushed / no-PR / auth handling, unchanged). A conflict is
`mergeable=false` and `mergeable_state=dirty` only.

| Observation | Outcome | reason | category |
| --- | --- | --- | --- |
| detail head SHA differs from the list head SHA | pending | `PR_HEAD_CHANGED` | `github_computing` |
| conflict confirmed, whatever the checks (green, red, running, none) | failed verdict (`failureReasons` `merge_conflict`, plus `ci_failed` when checks are settled and red), routed by `fail.return` | `PR_MERGE_CONFLICT` | `merge_conflict` |
| checks running / none / not conclusive | pending | `CI_CHECKS_PENDING` / `CI_CHECKS_NOT_CONCLUSIVE` | `ci_running` |
| checks red | failed verdict (`ci_failed`) | `CI_CHECKS_FAILED` | `ci_failed` |
| checks green, mergeability unknown (`mergeable` null or `unknown`) | pending | `PR_MERGEABILITY_UNKNOWN` | `github_computing` |
| checks green, `REVIEW_REQUIRED` | pending | `PR_APPROVAL_REQUIRED` | `approval_required` |
| checks green, `CHANGES_REQUESTED` | pending | `PR_CHANGES_REQUESTED` | `approval_required` |
| checks green, `APPROVED` or null, any other state (`clean`, `blocked`, `behind`, `unstable`, `has_hooks`) | passed | - | - |

`blocked`, `behind`, `unstable` with `mergeable=true` are never a conflict nor a wait: the Factory gate is CI + conflict +
required approvals. Transient GitHub errors use the `github_unavailable` category.

Evidence (additive keys, no DTO change): `ci-checks` pending evidence carries `category`, and `mergeable`, `mergeableState`,
`reviewDecision` when observed; a failed one carries `failureReasons` (absent on legacy evidence = `ci_failed`), `conflict`
(`repository`, `prNumber`, `prUrl`, `baseRef`, `baseSha`, `headRef`, `headSha`, `mergeableState`) and the observed state. The step
`poll` carries `category`; the `POLL_TIMEOUT_EXCEEDED` evidence carries `lastWaitCategory` and a message ending with
`(last wait: <category or reason>)`. Manual retry of `PR_MERGE_CONFLICT` under `fail.return` is refused like `CI_CHECKS_FAILED`.
The conflict replay needs the workflow version `coday-ticket-delivery@1.1.0` (1.0.0 is pinned by existing runs and unchanged).

Unchanged: polling interval (60 s default), window (1 800 s per step execution, `factory.polling.max-wait-seconds`, never reset by
a category change), `POLL_TIMEOUT_EXCEEDED` as a technical failure without return, and the correction budgets (`maxCycles`; polls
never consume them; exhaustion keeps the `waiting_human` gate). Verified by `GitHubChecksClientTest`, `PullRequestChecksCapabilityTest`,
`OutcomeTransitionCiTest`, `ExternalPollingSessionTest`, `WorkflowActionsServiceTest`, `CodayTicketDeliveryDefinitionTest` and the cockpit
`mappers.spec.ts`. Not verified: a real GitHub PR in conflict or with required reviews (to be checked manually).

## Workspace contract

With `factory.workspace.enabled=true` (default), **every code step**, including
standalone ticket-delivery sessions, requires a persisted READY/BUSY environment.
The owner is the parent Run ID for fragments, otherwise the workflow ID. Missing,
failed, unavailable or inconsistent environments fail the step; there is no
namespace-parent, submission-root or ancestor-directory discovery fallback.

`factory.workspace.enabled=false` is an explicit operator opt-out, not a repair.
It keeps the submitted root and records `workspaceProvenance=workspace-disabled`
and `workspaceChecksEnabled=false`. Source-level test compositions may omit the
resolver; production injects it through Spring.

Before each ready code step, Factory rereads the workflow rootCaseId and validates
the environment's namespace and owning case, exact local Git root and readable
HEAD. If baseCommit exists, HEAD must descend from it, not equal it. Ordinary
verification requires an attached branch. `prepare-work-branch` may inspect a
detached HEAD before preparation. HEAD/branch drift during verification rejects
the proof even when the command exits zero. This is not an immutable snapshot
of uncommitted files or a guarantee against concurrent filesystem replacement.

### Branch expectations: deliberately limited scope

The provisioning-time branch is an observation, often null/detached or stale,
not an authoritative policy. Factory looks for internal successful
`branch-preparation` evidence matching environmentId, with source
`factory-control-plane`, in the **owner and current fragment only**. It does
**not search earlier fragments**. Without a reliable expectation in that scope,
it requires an attached branch and reports
`branchExpectationSource=unavailable-attached-only`; it does not guess a branch
from agent prose. No cross-fragment evidence plumbing is introduced here.

The generic workflow evidence HTTP endpoint rejects `branch-preparation` with
`FACTORY_ONLY_EVIDENCE`, as it does oracle-result and human-decision. Internal
branch preparation writes directly to the repository. This change prevents new
HTTP forgeries; it does not retrospectively authenticate pre-upgrade records.
Before relying on old branch-preparation evidence, operators must establish its
provenance; do not treat an upgraded service as an audit of historical records.

### Standalone adoption: case parent is not environment owner

In `CapabilityExecutionService.resolveCaseFamily`, the standalone entry agent
reserves rootCaseId and runs in that case (`caseId=rootCaseId`, attempt
`parentCaseId=null`). Subsequent agent attempts have `parentCaseId=rootCaseId`.
By contrast, **WorkEnvironment.parentCaseId identifies the owning family root**,
not the entry attempt's null parent. `WorkEnvironmentWorkspaceStateAdapter`
projects that field as workspace caseId. Thus checking it against the refreshed
workflow rootCaseId is intentional; it must not be relaxed to accept null.

Standalone workflows containing a code step now adopt the AgentOS root workspace
in the sequencer **before claimStep changes an agent step to RUNNING**, and
before registering their first new durable agent attempt. `resolveCaseFamily`
reserves the root identity first; `StandaloneWorkspaceProvisioningService` persists
an empty provisioning intent owned by workflowId, then uses the same exact-root
HTTP creation (`worktree=true`, authenticated `X-External-User-Id`) and shared
`RootCaseWorkspaceAdoption` reader as parent Runs. Standalone REQUESTED/PREPARING
uses a single probe outside transactions; the durable continuation owns backoff.
Parent Runs keep their existing bounded polling. READY must expose an equipped, locally accessible absolute
path, exact Git root and readable HEAD. Its initial baseline must precede HEAD.
There is no GitProvisioner call, virtual path, second worktree, setup retry or
namespace-directory discovery. AgentOS children inherit the root through their
existing parentCaseId contract. Attempts capture the adopted environment before
dispatch, use physical-worktree occupancy and validate AgentOS path identity;
code resolves the same persisted root. Recovery acquires the same owner-fenced
occupation for a pending adopted attempt, and the existing local branch provider
recognizes this environment type without allocating another workspace.

The environment is attributed exclusively to `controllerRequest.actorId`,
persisted by authenticated HTTP/create-run boundaries even when request prose
is absent, and by the trusted parent-run driver for each fragment. Execution
body `actorId` is overwritten at compatibility start and is never a proxy
credential. Dispatch, prechecks and recovery do not fall back to body-derived
`controllerExecution.actorId` or historical environment `createdBy`. Missing
trusted attribution on old records requires explicit operator handling, not
implicit migration. Parent-run launch attribution still comes from its existing
authenticated launch intent; successor fragments inherit the persisted request
actor (or the authenticated escalation answerer).
Conflicting owners/namespaces/root cases/providers, multiple environments and
BUSY/decommissioned environments are refused without replacement. Only this
service's own PROVISIONING intent can be completed. READY re-adoption checks
physical identity and ancestry without updating its revision, branch observation
or initial baseline. Explicit AgentOS `FAILED` and proven permanent invariants
(relative/invalid root, changed physical root, owner identity mismatch, explicit
negative Git ancestry) are terminal, not wrapped as transient. Terminal refusal
marks only our unchanged pending intent (`provisioningFailure`), never a foreign,
READY, BUSY or decommissioned environment. Git ancestry exit 1 proves divergence;
Git inspection errors (other exits) remain transient. Terminal refusal is recorded through claim +
step failure; continuation never reexecutes the failed step or retries setup.
Recognized network/5xx/408/429 errors, missing workspace reads, PREPARING and
READY Git inspection unavailability retain intent and leave the step READY,
without an attempt or message dispatch. The common runSession boundary ensures
a durable continuation; only these transient pre-claim failures receive bounded
backoff (5 seconds to 5 minutes; 90 minutes from the first transient failure).
Other 4xx refusals persist terminal adoption failure through the same helper as
explicit FAILED/invariant refusals. Programming errors are not transient retries.
Interrupted waits retain intent and restore the interrupt flag; the worker releases
its claim by token CAS before returning, without waiting for lease expiry.
A crash during adoption or after its READY commit leaves a pre-claim step that
a new sequencer can safely prepare again, with the same root/environment and
baseline. Already registered/started attempts skip adoption and keep their
existing observation-only replay rules. Parent Runs retain their existing authenticated launch-intent/replay
semantics; only their workspace read/adopt loop is shared.

The explicit workspace-disabled opt-out remains. Agent/human-only workflows do
not request a workspace. Code-only workflows still require an externally
established real environment; this change does not invent a root agent for them.
Legacy polling is refused for standalone agent/code workflows while workspace
checks are enabled because it cannot honor this case-family/fencing contract.
With both adapter and workspace checks explicitly disabled, the mere presence
of the provisioning bean no longer prevents the legacy opt-out. Parent-run
polling remains refused. Disabled adapter + enabled workspace is rejected by
preparation before root reservation, environment insertion or AgentOS creation.
Recovery checks the authenticated actor of a pending workspace attempt before
claiming it; a legacy parent without that actor stays PENDING, not CLAIMING.
Old nonterminal attempts are not silently rebound,
and failed or foreign existing environments require explicit operator handling.
The deployment still requires AgentOS and Factory to see the same local
filesystem; remote path translation is not implemented.

## Whitelist and trust boundary

Only the exact target root's `factory/verification.json` resolves names. The
schema remains unchanged (`command`, optional positive `timeoutMs`), with no
`preflightCommand`. Manifest/name refusals follow the existing durable step
failure path. There is no added global executable precheck before progress is
loaded or on replay of terminal steps. Namespace prechecks that predate this
patch are not redesigned.

The target-repository whitelist is the existing trust model, **not an anti-agent
sandbox**. Manifest, script, Nx/package configuration and build code are mutable
repository content. This patch does not add signed provenance or partial guards
on selected files. Existing bounded log capture, including possible loss of the
tail of long output, is unchanged.

## Real build and prerequisites

From the **exact target repository root**, the whitelisted `build` runs:

```sh
node scripts/factory-build.mjs
```

The script checks prerequisites before scheduling work: Node >=24, pnpm 10,
JDK 25 selected through JAVA_HOME/PATH, .git, nx.json, pnpm-lock.yaml, installed
local Nx and both Gradle wrappers. Install dependencies beforehand in the target
workspace with `pnpm install --frozen-lockfile`. The Factory process must see
these tools and filesystem paths. Gradle dependencies/network, additional task
requirements, memory and ports remain prerequisites of their respective tasks;
the initial checks are not exhaustive. They run **at the code step**, not before
expensive agent turns.

After resolving nonempty build/lint/test project sets through Nx, it runs:

```sh
pnpm nx run-many --targets=build,lint,test,check-openapi-spec --parallel=2 --skip-nx-cache
```

This uses existing Nx targets and local Gradle inference plugins for TypeScript,
Angular, AgentOS and Factory compilation/checks. It verifies the **full monorepo**
in the absence of an authoritative affected baseline, not an affected-scope
optimization. Pre-existing unrelated failures may block it. It does not imply
browser E2E or manual web/terminal validation. The manifest's 1,800,000 ms budget
is not a promise that a cold full build will finish in 30 minutes.

## Validation commands and current limitation

**No shell execution tool was available during implementation/review follow-up.**
No compilation, targeted test, integration test or real build was executed.
Static review is not a passing validation; test execution remains a release
blocker. From repository root, with JDK 25 and Node/pnpm dependencies installed:

```sh
(cd factory && ./gradlew :factory-verification-core:test --tests '*VerificationManifestTest' --tests '*VerificationDeclarationTest')
(cd factory && ./gradlew :factory-service:test --tests '*RunWorktreeResolverTest' --tests '*CapabilityResolverTest' --tests '*CodeVerificationFactsTest' --tests '*SessionSequencerIntegrationTest' --tests '*RunDrivingLoopIntegrationTest' --tests '*WorkflowControllerHttpTest' --tests '*StandaloneWorkspaceProvisioningIntegrationTest' --tests '*ParentRunWorkspaceProvisioningIntegrationTest' --tests '*ParentRunWorkspaceValidationIntegrationTest' --tests '*ParentRunCodeOccupancyIntegrationTest' --tests '*AgentOsProxyMockTest' --tests '*DefaultAgentOsExecutionAdapterTest' --tests '*BridgeRecoveryWorkerWorkspacePreflightTest' --tests '*AgentStepQuestionOccupancyTransferIntegrationTest')
pnpm nx test scripts
node scripts/factory-build.mjs
```

Integration tests use the established embedded Neo4j fixture. Added/adapted
regressions cover strict standalone refusal, explicit opt-out, detached then
attached branch, reliable branch expectations, baseline ancestry, root case
refresh/mismatch, durable preparation/manifest failure and terminal replay,
HEAD before/after and timeout, linked worktree refs, declarative whitelist
resolution without execution/ancestor search, real build declaration and
prerequisite failure, and generic HTTP evidence forgery rejection. Follow-up
regressions add a standalone entry agent + child + code sequence against a real
linked Git worktree, real durable result submission and occupancy release, exact
code cwd and terminal replay; asynchronous adoption, absent/preparing/failed
workspace, durable failed-intent replay, owner/root mismatch, missing actor,
BUSY/decommissioned refusal and baseline preservation after an agent commit.
Only the remote AgentOS worker/HTTP boundary is doubled in these integration
fixtures. Parent-run adoption/occupancy suites remain required non-regressions.
Reviewer follow-up tests additionally exercise a crash after real READY adoption
but before claim through a restarted sequencer, transient absence/PREPARING/
network/READY-error/interruption then explicit continuation, interrupted polling,
body actor spoofing with and without trusted request attribution, authenticated
compatibility start without prose, parent-fragment actor persistence and the
explicit disabled-workspace polling opt-out. Mock HTTP verifies exact root
`worktree=true`, replay without another creation, Default adapter adoption of that
root, child-only parent inheritance and foreign root refusal. Final-review
regressions refresh recovery/answer-transfer actors, assert actorless recovery
leaves the attempt unchanged across two sweeps, reject polling before resource
creation and persist permanent adoption refusals through sequencer replay.
Direct adoption cases distinguish negative ancestry from Git unavailability and
reject owner drift / physical-root replacement without overwriting those records.

The compatibility start route already accepts caller-provided `relations.runId`.
For agent dispatch, that relation alone cannot prove case-family ownership:
preflight checks environment owner/namespace against the persisted workflow root,
and the authenticated request actor is not taken from the body. A forged relation
with no matching persisted root is refused before case creation/start (regression
added). However this is NOT general parent-fragment authorization: the existing
code-only path selects an owner from the relation and skips case comparison when
workflow rootCaseId is null. Thus a same-scope/namespace code-only workflow can
potentially select another Run's environment; code execution has no AgentOS actor
ACL check. This pre-existing compatibility-path risk is reported, not repaired
by general relation/membership plumbing in this follow-up. No claim of complete
cross-workflow authorization is made.
None of these new tests has been executed in this tool environment. Old records
without request attribution are not backfilled; even an empty authenticated
request is now persisted and participates in new start-command identity. No
compatibility migration of historical start hashes is claimed. Continuation
handoff/ack is transactional; execution uses a short token-fenced lease claim,
not a transaction held over polling or agent work. Full turns remain on the
existing scheduler. After an ungraceful crash recovery may wait up to the fixed
two-hour lease; no heartbeat framework is added. Agent RUNNING states/attempt
fences remain authoritative: continuation replay is not an automatic agent retry.
A distinct durable source arriving during a claim requests a new wake cycle;
ack/defer consumes that wake and clears the prior attempts/deadline/diagnostic.
Repeated delivery of the current source does not reset its retry budget.
Result handoff uses persisted submission repoRoot/ticket where available; legacy
results carry explicit deferred namespace-resolution provenance. HTTP resolution
runs only after the durable claim, outside the handoff transaction, with bounded
recognized-transport retries and no silent '.' fallback. Explicit resubmission
after dead uses the existing submission path; terminal/removed step guards are
not relaxed. Previously dispatched events without a durable continuation are not
retroactively repaired.

## Deployment order (no incident repair claimed)

1. Run the commands above and resolve actual failures before release.
2. After approval, deploy the corrected Factory backend and deliver the
   manifest/script in the intended target repository revision. Do not copy them
   into a namespace parent or unrelated external checkout.
3. Prepare tools/dependencies in the exact run workspace. Correlate owner,
   environment, rootCaseId, canonical path, actual branch/HEAD and any historical
   branch expectation. New standalone agent/code workflows now request and adopt
   their root workspace automatically; this does not migrate old failed intents
   or repair a foreign environment by ignoring the ownership guard.
4. Only after the deployed service and actual workspace are verified, consider
   an explicitly approved retry through existing human-governed mechanisms.

This patch does not prove the incident's effective path, run definition/version
or root cause. It changes no run, definition or workflow and performs no retry.
Deploying code alone neither prepares an old workspace nor repairs a failed run.
