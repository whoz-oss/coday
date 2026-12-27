---
name: factory-workflow-authoring
description: Conversationally co-design, validate and register immutable Factory workflows through FACTORY_AUTHORING, with explicit step contracts and separate authorized launch.
---

# Factory workflow authoring

## Co-design the flow before encoding it

Lead a short conversation, not a JSON dump or a mandatory questionnaire. Establish the user's objective, expected input and output/deliverable from the request and available context. Reuse known scope, constraints, decisions and approvals; do not ask the user to repeat them. Propose a minimal flow in plain language or a simple `Analyze → Human approval → Produce deliverable` diagram, stating reasonable defaults and assumptions.

When a meaningful choice is missing and cannot be inferred, ask **one focused question at a time**, preferably with a proposed default. For example: “I suggest approval before implementation so no changes begin without your decision. Is that the right checkpoint?” Do not require a separate approval for every field. Validate significant choices (scope, deliverable, responsibility, approval placement, dependencies) through a concise summary and adjust it with the user. If the request already settles them, proceed without redundant gates.

For each step, describe a readable name, its agent or human role, purpose/prompt, pre-actions (preparation), post-actions (deliverables/evidence), and any needed predecessors. Human steps must state what decision is being made and what evidence the person needs. Use code responsibility only for an existing configured verifier, not to invent an executable action. Generate technical IDs, `schemaVersion` and other internal structure yourself; propose a workflow type/version from the registry rather than making the user fill out a schema or calculate a hash.

Use actual namespace agent discovery **if exposed by the current environment**, following its real tool schema or configured namespace UI. `FACTORY_AUTHORING` lists definitions, not agents. Never invent a discovery tool or infer that an agent is enabled merely from a repository name, example or another namespace. If discovery is unavailable, keep a useful role-based draft, clearly mark assignments unverified, and request the actual namespace selection only when needed to finalize it. Do not claim execution readiness without evidence.

### Dependencies are not prose prerequisites

Map pre-actions / prompt / post-actions to `entry` / `mission` / `exit`. A pre-action such as “Read the approved analysis” is an executor obligation, **not** a scheduler gate: use `dependsOn` for the analysis and approval steps that must complete first. `dependsOn` is required in JSON, but predecessors are optional in the conversation (`[]` for a root). Multiple predecessors form a join: all must complete. Show fanout/joins only when useful work really can run independently; prefer a simple chain otherwise.

A human approval step uses the existing Factory checkpoint: after its predecessors complete, it waits for an authenticated human decision in Factory. Approval completes the step; rejection fails it and blocks the dependants, unless the step declares `outcomeTransitions.fail.return` (see "Human checkpoints" below), in which case the rejection sends the work back to an earlier step. Dependent work cannot proceed without completion. Conversational design validation is not a runtime approval. Use only the explicit named-route decision and join contract below for conditional work. Do not invent optional edges, expression predicates or dependency cycles: dependsOn remains a DAG. Bounded automatic correction is supported only through the outcomeTransitions contract below; never encode a return in dependsOn.

Revise the current draft incrementally. Preserve accepted decisions, unchanged contracts, step IDs, dependencies and plugin settings; explain the changed part and its downstream impact. Do not silently drop an approval dependency when inserting, removing or renaming a step. Keep readable names separate from stable internal IDs.

### Short co-design example

The role labels below are illustrative, not a discovered agent catalog.

> User: Design a workflow to turn a support ticket into a customer reply. A person must approve it.
>
> Assistant: Input: the ticket and approved support guidance; output: a customer-ready reply, with no sending. I suggest `Draft reply (agent) → Approve reply (human)`. The draft step reads the ticket and guidance, writes a reply and records uncertainties; the human checks accuracy and tone before recording the decision in Factory. Is approval of the final text sufficient, or do you need a separate analysis first?
>
> User: Add analysis first, and have me approve that before drafting too.
>
> Assistant: Revised: `Analyze ticket (agent) → Approve analysis (human) → Draft reply (agent) → Approve reply (human)`. Analysis produces findings and uncertainties from the ticket/guidance. Your first decision approves that evidence; drafting depends on it, reads the approved findings and preserves them with the reply. Final approval remains in place; nothing sends the reply. I'll use agents verified in your namespace and generate the internal IDs. This is still a design draft, not saved.
>
> User: Yes, register that, don't launch it.
>
> Assistant: I'll register this four-step flow with both human checkpoints and no sending or launch, using the verified assignments. I'll validate it first and correct any schema errors, then report the registered version/hash and where to view it.

If a significant choice remains unresolved (including unavailable agent assignments), settle that choice before registration rather than treating the example's last turn as blanket authority for a different design.

## Canonical definition and step contracts

Encode the agreed flow using the same canonical JSON as the Cockpit composer; show JSON only when useful or requested, not as the primary design experience. A definition requires `schemaVersion: "1"`, safe `workflowType`, strict `MAJOR.MINOR.PATCH` `version`, nonblank `title` (at most 256 characters), and 1–500 `steps`. Safe IDs contain 1–128 letters, digits, dots, underscores or hyphens and start with a letter or digit. Versions have no leading zeroes except `0`.

Each block requires unique `id`, nonblank `name` (at most 256 characters), a `responsibility` object with `kind` (`agent`, `human` or `code`) and `name`, and `dependsOn: []` or predecessor IDs. The responsibility name is nonblank and at most 256 characters; for an agent it must be the actual enabled agent name in the intended namespace. Never invent a catalog. Use separate blocks for separate agents. All references must exist, be unique and form an acyclic graph. Preserve existing human/code responsibilities and plugin routing unless explicitly asked to change them.

An agent block may also set `responsibility.model`, the alias or API name of the AgentOS model its step case runs on: `"responsibility": {"kind": "agent", "name": "<verified namespace agent name>", "model": "<model alias>"}`. It is for agent steps only (on a human or code step it is refused with `INVALID_RESPONSIBILITY`). The value is 1–128 characters of letters, digits, `.`, `_`, `:`, `/` or `-`, starts with a letter or digit and is never a URL (otherwise `INVALID_VALUE` at `steps[i].responsibility.model`). Schema validation does not check that the model exists: AgentOS checks it when the step case is created, and an unknown name fails the step. The model is fixed when the step case is created. Omitting `model` (or `null`) keeps the agent default and leaves the definition hash unchanged; adding or changing it is a new version.

Agent steps run without delegation by default: Factory creates the step case with AgentOS `delegation: false`, because it follows the events of the step case only. An agent that has `subAgents` keeps its tools but gets no delegation tool and is told so. Write each mission so that the agent of the step can do it with its own tools, and put work that needs another agent in its own step instead of expecting a sub-agent to do it.

`responsibility.delegation: true` (agent steps only, **beta**) lets the agent of that step delegate to its `subAgents`. Use it only when the user asks for it, for example to test delegation in a workflow, and say what it implies: Factory does not follow the sub-cases, only the result the agent reports, and a delegation that stays longer than the inactivity budget of the step without any event in the step case can make Factory stop the step. Omit the key otherwise; `false` is the same as absent. On a human or code step, `true` is refused with `INVALID_RESPONSIBILITY`; adding it to a step is a new version.

A definition is shared, immutable and may be launched on namespaces whose repositories have different main branches: it must not hard-code a base or target branch name (`main`, `master`, `develop`…). Write "the base branch of the run" (the branch the worktree was created from) and let an early step work it out and report it to the following steps. Factory does not pass the base branch name to agents today, so never promise a brief field for it. A work-branch naming convention is a repository convention: a `mission` may state it, it is not a namespace branch.

New agent blocks must have all three contract fields together:

```json
{
  "id": "analyze",
  "name": "Analyze request",
  "responsibility": { "kind": "agent", "name": "<verified namespace agent name>" },
  "dependsOn": [],
  "entry": ["Clarify missing intention with the user before proceeding."],
  "mission": "Analyze only the requested scope; do not implement.",
  "exit": ["Provide durable findings and verification evidence; state unresolved questions."]
}
```

`entry` and `exit` are ordered prose arrays, at most 50 nonblank strings of at most 4,000 characters each; empty arrays are valid. `mission` is nonblank and at most 16,000 characters. These are obligations, not executable actions or machine-verified completion predicates. Explicitly include critical scope, handoff/artifact preservation, deliverables and verification obligations. Never put secrets in prose. Factory retains technical result submission, authorization, approvals and configured validation. No Git subsystem or permissions are granted by prose.

Omitting all three fields is legacy compatibility, not an empty explicit prompt. Generic legacy adoption needs deliberate review of run-brief creation/preservation obligations. Gitay branch obligations and A11yReviewer authoritative changed-file/range scope are runtime-derived: do not claim a static prompt safely converts them. Keep existing special legacy steps pending an explicit backend/context decision. Human/code prose does not replace approval or verifier implementations.

## Conditional decisions: one route or several, then a common join

When the request needs a choice, describe it conversationally: “Architect chooses frontend, backend, or both; Review waits for all chosen implementations.” Clarify whether multiple choices are allowed only if the request does not settle it. Fullstack means selecting both named routes, never a magic third route. Keep ordinary predecessors as AND dependencies. Ask what common step should wait for the selected work; do not infer routing from pre/post-action prose, PASS/FAIL, human rejection or an agent's narrative.

The initial contract supports exactly one decision group per workflow, 2–16 named routes, distinct targets, a single step per branch, and exactly one explicit join. Each branch depends only on the decision and is consumed only by the join. The join lists every route target in dependsOn, and may also have ordinary dependencies that must succeed. Nested, overlapping and multi-step branches are rejected; simplify the scope rather than quietly dropping intermediate steps or approvals. Human/code branches are supported with their normal approval/verifier semantics. Scheduling stays sequential in the shared worktree, not parallel.

Canonical example (names are illustrative, not verified assignments):

```json
{
  "schemaVersion": "1", "workflowType": "scoped-implementation", "version": "1.0.0",
  "title": "Choose implementation scope then review",
  "steps": [
    {"id":"architect","name":"Select scope","responsibility":{"kind":"agent","name":"Architect"},"dependsOn":[],
     "entry":["Read the request; clarify missing scope."],"mission":"Choose frontend, backend, or both.","exit":["Explain scope and submit the named routes."],
     "decision":{"mode":"multiple","routes":[{"name":"frontend","target":"implement-front"},{"name":"backend","target":"implement-back"}]}},
    {"id":"implement-front","name":"Frontend","responsibility":{"kind":"agent","name":"Frontend"},"dependsOn":["architect"],
     "entry":["Read Architect's handoff."],"mission":"Implement only the selected frontend scope.","exit":["Report changes and actual verification."]},
    {"id":"implement-back","name":"Backend","responsibility":{"kind":"agent","name":"Backend"},"dependsOn":["architect"],
     "entry":["Read Architect's handoff."],"mission":"Implement only the selected backend scope.","exit":["Report changes and actual verification."]},
    {"id":"review","name":"Common review","responsibility":{"kind":"agent","name":"Reviewer"},"dependsOn":["implement-front","implement-back"],"join":"architect",
     "entry":["Read every selected implementation's evidence."],"mission":"Review the selected changes only.","exit":["Report findings and residual risks."]}
  ]
}
```

`decision.mode` is `single` (exactly one) or `multiple` (one or more). Agents return route **names**, not arbitrary target IDs. The runtime tool remains the existing `FACTORY_WORKER__submitStepResult`; its structured argument for both routes is:

Inspect the exposed HTTP_API schema: parameters are `Idempotency-Key` and `body`; attemptId is inside body (not a separate path/query parameter). Send these tool arguments:

```json
{"Idempotency-Key":"<Factory submission ID>","body":{"attemptId":"<Factory attempt ID>","result":{"status":"PASS","summary":"Both frontend and backend changes are required.","claims":{"modifiedFiles":[]},"selectedRoutes":["frontend","backend"]}}}
```

For one route, use `["frontend"]` or `["backend"]` instead. Omit selectedRoutes on ordinary steps and on FAIL/NEEDS_RESEARCH. Missing/empty/unknown/duplicate/out-of-mode choices are rejected, never inferred from prose. PASS submission alone does not activate work: configured validators and auto-oracles must also succeed. Accepted routing is pinned to result ID/hash and attempt ID; a later retry cannot silently replace it. Nonselected steps are `skipped`, `executed=false`, not failed or succeeded. The join waits for every selected success; failed selected work blocks it, and human/research waits are not successes. Routing fields are omitted entirely on legacy workflows, preserving their definition hashes and AND behavior.

## Outcome transitions and bounded correction

A step may declare `outcomeTransitions: {pass?: {action: "continue" | "activate", target?: string}, fail?: {action: "block" | "return", target?: string, maxCycles?: number}, needsResearch?: {action: "block" | "return", target?: string, maxCycles?: number}}`. Target is required only for activate/return and forbidden otherwise. maxCycles is accepted only on return, an integer from 1 to 10, default 2 correction cycles AFTER the initial execution. PASS activate names a direct nonconditional successor, preserving all other DAG activations and every AND dependency. It is initially redundant with the DAG, not an exclusive choice, jump or approval bypass; use decision for conditional selection.

`needsResearch` is valid on agent steps only when it is `return` (code and human steps never produce NEEDS_RESEARCH). Omitting it, or declaring `"block"`, preserves the append-only `needs-research` proof and parks the step in `needs_research` until a governed human `resume_research`; Factory never spawns an undeclared research agent. `"return"` routes a finalized, Factory-accepted NEEDS_RESEARCH result of the current execution back to the step itself or an ancestor, with the same replay, `correctionContext` (summary, findings, artifacts, claims, workspace evidence) and region budget as `fail.return`: a `fail.return` and a `needsResearch.return` on steps whose target replays the same region share one `maxCycles` and must declare the same value. Example: `builder-implement` declares `"needsResearch":{"action":"return","target":"architect-design","maxCycles":2}` so a plan question of the builder goes back to the architect; after the budget is spent the workflow waits for human intervention.

Runtime support is currently standalone only. Parent-Run fragments declaring outcomeTransitions are explicitly refused at initialization; do not author such fragments as execution-ready. `fail.return` is supported on agent steps (for a finalized, Factory-accepted FAIL result), on `human` steps (for a reviewer Reject) and on the `github-pr-checks` code step (for a real red CI verdict); `needsResearch.return` is supported on agent steps only (for a finalized, Factory-accepted NEEDS_RESEARCH result). Runtime failure/closure, indeterminate execution, code failures/refusals and validator rejection of PASS never trigger `fail.return`; a NEEDS_RESEARCH result only triggers the separate `needsResearch.return`. A return target must be self or an ancestor. Replay invalidates target plus all descendants, creates new execution identities and new agent attempts, and reopens required human checkpoints as new interactions. Old successes and old approvals cannot satisfy replayed steps. A decision region must be wholly replayed or wholly outside; partial regions and distinct overlapping replay regions are rejected. The replay region of a return is its target plus all the descendants of that target. Two returns (`fail.return` or `needsResearch.return`, on any step) whose regions share at least one step must name the **same target** and the **same `maxCycles`** (omitted means 2, so omitted and `2` agree, `3` does not); otherwise validation fails with `INVALID_VALUE` at `steps.outcomeTransitions` and `details.reason = "overlapping_return_regions"`. A return to a later step always lies inside the region of a return to an earlier one, so nested returns are rejected: do not give each step its own return target. Gitay/branch initialization cannot be included in replay. Keep setup outside the correction region and reuse the existing worktree, branch and PR.

Rejected example: `plan` → `approve` (human, `fail.return` → `plan`) → `build` → `review` (`fail.return` → `build`). The region of `approve` is {plan, approve, build, review}, that of `review` is {build, review}: they overlap without being the same set, so `overlapping_return_regions`. Accepted example: the same flow where `review` also returns to `plan` with the same `maxCycles` as `approve` (and `build` too, if it declares `needsResearch.return`). The trade-off is that every correction reopens the plan and the gate.

Example: review declares `"outcomeTransitions":{"fail":{"action":"return","target":"analyze","maxCycles":2}}`. Review's accepted FAIL returns to analyze, not to a hard-coded agent. After two failed correction cycles the workflow waits for human intervention. This version does not reset the budget through an approval; inspect the evidence and create a separately authorized successor run for further work. No definition or historical run is migrated automatically.

## Human checkpoints: comments, buttons and send-back

A `human` step may declare an optional `checkpoint` to set its two buttons: `"checkpoint":{"approve":{"label":"Approve","comment":"optional"},"reject":{"label":"Request changes","comment":"required"}}`. Only `approve` and `reject` exist; every other key, and the setting on a non-human step, is refused. `label` is 1-64 characters (default "Approve" / "Reject"). `comment` is `none` (the button takes no comment), `optional` (the default) or `required` (a blank comment is refused with `COMMENT_REQUIRED`; a comment on a `none` button with `COMMENT_NOT_ALLOWED`). Both parts are optional, and omitting `checkpoint` keeps today's behaviour and the definition hash. A gate copies its rules when it opens: a definition change never alters a gate already waiting.

The reviewer comment is stored as plain text with the decision. When the human step also declares `outcomeTransitions.fail` with `"action":"return"`, a Reject sends the work back: the target step and everything after it are replayed (the gate included, so it reopens on the new version), and the comment reaches the replayed agent in `correctionContext` with the instruction to address each point of the feedback and update its previous work rather than start over. The instruction names no Git host, branch or pull request: if your workflow needs the agent to amend an existing branch or PR, say so in the `mission` of the step that is sent back. The step sent back must come after any step that creates the work branch (a replay region cannot recreate it). The round limit is `maxCycles` (default 2); when it is spent the workflow waits for the human decision on the correction budget. Without `fail.return` (or with `"block"`), a Reject fails the step and blocks its dependants, as before.

The gate also shows what is being reviewed: for each direct predecessor, the accepted summary and markdown artifacts of its result, plus the `mission` of the human step as reviewer instructions. There is no extra worker API: ask the agent, in its mission, to put what it submits and a link (pull request, merge request, page, any URL) in the summary of its result.

The gate display has limits. Only **direct predecessors** (the `dependsOn` of the gate) are shown, and only their accepted PASS agent result: a step further up the chain is not shown, so list the needed step in the gate's `dependsOn` or ask the predecessor to carry the information; a predecessor without summary nor markdown artifact (for example a human or code step) shows nothing. Per result, the `summary` is at most 2000 characters, there are at most 8 artifacts, only those with `markdown` encoding are kept, each at most 256 KB, and the whole gate content is cut at 256 KB in total. The cockpit shows them as plain text in which URLs are clickable links, not as rendered markdown, plus an "Open Case" link to the agent conversation: write gate-facing summaries as readable plain text with full URLs.

Example: `plan` (agent) -> `review` (human, `"checkpoint":{"reject":{"label":"Request changes","comment":"required"}}`, `"outcomeTransitions":{"fail":{"action":"return","target":"plan","maxCycles":3}}`) -> `build` (agent). Approve starts `build`. Request changes sends the reviewer's comment back to `plan`, which updates its work; `review` then reopens on the new version.

## Questions to a human during an agent step

An agent step asks a human with the standard AgentOS `queryUser` tool. Every Factory brief already tells the agent to call it when clarification is required, so the author enables nothing; a `mission` may forbid it (a fully autonomous step) or require it at a precise point. While a question is unanswered the step is `waiting_human`: this is not a verdict and consumes no correction budget. The human answers in the Factory cockpit, with 1 to 2000 characters (for a single-choice question, one of the options). The same attempt then continues in the same case, sees the question and the answer in its conversation, and submits its result normally. An unanswered question is bounded by the Factory human-wait timeout (`factory.adapter.agentos.human-wait-timeout-ms`, 24 h by default).

The `FACTORY_WORKER__ask_step_question` tool named in older material is no longer exposed (the worker integration only has `submitStepResult`): never rely on it in step instructions. A decision or approval of record belongs to a `human` step, not to a question.

## External polling and CI checks

A step can wait for an external condition without holding a worker. Factory parks it in the non-terminal status `waiting_external`, frees the slot and re-runs the step through a delayed outbox wake every 60 s (agent `retryAfterSeconds` 30–300 tunes it), for at most 30 min per step execution. A poll never consumes the `outcomeTransitions.fail.maxCycles` budget; a step still pending after 30 min fails with `POLL_TIMEOUT_EXCEEDED` (a technical failure: it blocks and never returns).

Two ways to wait: the deterministic code step `responsibility: {"kind":"code","name":"github-pr-checks"}` polls the GitHub checks, the mergeability and the required approvals of the run branch pull request with no LLM call (Factory uses the GitHub key assigned to the workstream of the run); or an agent step whose instructions ask it to wait submits `status: IN_PROGRESS` (optional `retryAfterSeconds`, never with `selectedRoutes`), and Factory calls it again as attempt N+1 on the same case.

Place `github-pr-checks` after the step that marks the pull request ready for review: a draft PR is refused (`CI_PR_IS_DRAFT`) because `validate.yml` skips every job on drafts. The verdict is bound to the PR head SHA, so a stale green CI of an older commit never passes the step. `github-pr-checks` is the only code step that may declare `outcomeTransitions.fail.return` (example target: the design step); it is taken only for a real red CI verdict (failed checks and log excerpts are handed over in `correctionContext`) or a confirmed merge conflict with the base branch (`PR_MERGE_CONFLICT`: repository, PR, branches and SHAs are handed over, the target must merge the base branch into the PR branch). A missing required approval and a mergeability GitHub is still computing are polls: no budget, and the 30 min timeout blocks. Timeout, missing token, draft or missing PR and authentication errors block and consume no budget.

## Launch inputs

A definition may declare what a launch needs with an optional top-level `inputs` array (at most 20 items): `{"name", "label", "type", "required", "help"}`. `name` matches `^[a-z][A-Za-z0-9_]{0,63}$` and is unique; `label` is 1–128 characters; `type` is `text` (1–256 characters), `integer` (positive, at most 12 digits) or `ticket` (`ABC-123`, `#123`, `123`, `owner/repo#123`); `required` defaults to `false`; `help` (1–500 characters) is shown under the field. The Cockpit launch form renders exactly these inputs and Factory validates the create-run `parameters` against the pinned definition (400 `INVALID_START_REQUEST` on an unknown, missing required or badly typed parameter).

The input named `ticket` keeps its special meaning: its value is the run ticket (branch name, agent brief, title prefix). Any other input reaches the agents in their brief under `launchInputs`. A definition without `inputs` keeps the legacy contract (one optional free-text `ticket`); `"inputs": []` accepts no parameter. Inputs are part of the canonical hash: declare or change them in a NEW version, never edit a registered one.

```json
"inputs": [{"name": "ticket", "label": "GitHub issue", "type": "integer", "required": true, "help": "Issue number, e.g. 1912."}]
```

## Validation, registration and launch

Before registration, show the agreed human-readable flow with roles, key pre/post-actions, dependencies and any remaining assumptions. For a design-only or ambiguous request, provide the draft and ask whether to register; never interpret “design” as permission to save. When registration is already explicitly authorized and the summary reflects the agreed choices, complete it without another redundant confirmation. Material changes still need user validation. Tool confirmation gates remain separate and must be respected.

The authoritative validator is `factory/factory-service/src/main/kotlin/io/whozoss/factory/workflow/domain/WorkflowDefinition.kt` and its graph validator. Unknown fields, partial contracts, duplicate IDs, missing dependencies, self-dependencies and cycles fail validation. UI early feedback never replaces server validation. Only use recognized optional `execution: { "plugin": "..." }` and `trustedExecution: { "allowedPaths": [...] }` when authorized; preserve untouched values.

The existing organization-scoped HTTP registry supports:

- `GET /api/factory/workflow-definitions`
- `GET /api/factory/workflow-definitions/{workflowType}/{version}`
- `POST /api/factory/workflow-definitions/validate` for authoritative dry-run validation (no persistence or execution).
- `POST /api/factory/workflow-definitions` with the canonical definition JSON for atomic immutable registration, idempotent for identical canonical content. The authoring tool does not send `If-None-Match: *` (that optional UI precondition rejects even identical replays).

Treat `(workflowType, version)` as immutable. On conflict, choose a new version rather than overwrite/delete a pinned definition. The server validates/normalizes and returns identity plus its canonical SHA-256 `definitionHash` inside the `data` envelope. Do not supply a guessed hash. Changes require a new version; existing runs remain pinned.

Saving must never auto-run. Only after an explicit launch request use `FACTORY_WORKSTREAM__start_workflow` (`POST /api/factory/workstream-service/workflows?namespaceId=<assignment UUID>`), with `workflowType`, `definitionVersion` and exact server `definitionHash` in the body, and caller-owned `Idempotency-Key` header. Version and hash must be supplied together. Re-read stale identity/hash failures, never silently switch to latest. A saved definition is not execution evidence.

## Author autonomously through actual tools

When the user authorizes authoring and registration, complete validation and registration yourself; do not stop at a file draft or request manual file import. Inspect the actually exposed tool schemas first; the source contract is `factory/factory-service/openapi/factory-authoring-http-api.yaml`. Use list/get to inspect existing identities and retrieve the source definition when revising one. Do not assume tools exist merely because this skill names them. The dedicated `FACTORY_AUTHORING` HTTP_API integration defines exactly:

- `FACTORY_AUTHORING__list_definitions` with `{}` to inspect existing identities.
- `FACTORY_AUTHORING__get_definition` with `{"workflowType":"request-review","version":"1.0.0"}` to preserve the existing canonical shape when editing.
- `FACTORY_AUTHORING__validate_definition` with `{"body": <canonical definition object>}`. A successful dry run is not registration.
- `FACTORY_AUTHORING__register_definition` with the identical `{"body": <canonical definition object>}` after successful validation. No file import, overwrite, delete or launch is performed.

For example, pass this structured argument to validation, then unchanged to registration (substitute real available agent names for agent steps):

```json
{
  "body": {
    "schemaVersion": "1",
    "workflowType": "request-review",
    "version": "1.0.0",
    "title": "Human request review",
    "steps": [{
      "id": "review",
      "name": "Review request",
      "responsibility": {"kind": "human", "name": "reviewer"},
      "dependsOn": [],
      "entry": ["Read the request and attached evidence."],
      "mission": "Make the human approval decision in Factory.",
      "exit": ["Record the decision and its rationale."]
    }]
  }
}
```

On 400, use `error.code` and `error.details.path` to correct the definition and revalidate. On 409 with different content, choose a new version, never overwrite or delete the prior one. After an ambiguous registration timeout, retry the identical payload or read that identity and compare the server hash. Preserve the returned `data.workflowType`, `data.version`, `data.definitionHash` as registration evidence. Finish by showing those actual values, a short flow recap and the next step: open Factory Cockpit **Workflows → the registered type/version** to visualize the dependency diagram and inspect each step's Pre-actions / Prompt / Post-actions. State that no run was launched. A validation hash alone is not evidence of saving. Do not claim schema validation checked agent availability, execution-plugin readiness or launch authority.

Only after explicit launch authorization, call `FACTORY_WORKSTREAM__start_workflow`, for example:

```json
{
  "namespaceId": "<assignment namespace UUID>",
  "Idempotency-Key": "request-review-launch-001",
  "body": {
    "workflowType": "request-review",
    "definitionVersion": "1.0.0",
    "definitionHash": "<exact hash returned by registration>"
  }
}
```

Use the actual UUID and hash, not these placeholders. Registration never implies launch permission. A queued launch is not execution completion. `FACTORY_WORKER` submits attempt results only; its narrow result capability cannot authorize authoring. Use the separately configured ordinary Factory operator Auth Setting. Definitions are organization-owned; launch resolves or initializes the assignment namespace's workstream within the authenticated organization. Existing mappings, metadata, status and allowed types are preserved; paused/archived mappings are refused. No manual mapping is needed for first launch. Request field types, strict numeric x.y.z version (no leading zeroes except 0), canonical hash format/pairing and idempotency key are validated before initialization. Definition lookup and exact hash matching follow initialization: an unknown type or stale canonical hash can leave a mapping but no run. Reads and retry never initialize mappings. Do not invent organization, workstream or identity headers.

If tools or the selected skill are unavailable, explain the concrete observed limitation (for example an integration connection failure, missing binding or unreadable skill), provide a useful unsaved flow/contract draft and identify the needed setup; never claim saved, validated or launched without actual results. Setup is in `factory/tools/FACTORY_WORKSTREAM_HTTP_API.md`: attach `FACTORY_AUTHORING` and select this skill through the real AgentOS namespace mechanisms. Respect the configured integration and security mode: ordinary operator authentication is required in `auth` mode, while `local` mode needs no token. Do not ask for secrets in chat or instruct token minting merely because tools are unavailable; never embed credentials in a definition. Use the existing per-agent tool allowlist to restrict authoring tools to trusted agents. Standard HTTP_API write confirmation semantics apply: the advanced agent requests confirmation on every non-GET call; simple agents do not enforce that gate, so restrict their write tools with the allowlist. Prior authoring authorization does not bypass tool confirmation gates. A skill cannot grant tools, credentials or bypass those gates.

See `factory/factory-service/src/main/kotlin/io/whozoss/factory/workflow/domain/WorkflowDefinition.kt`, `.../workflow/domain/OutcomeTransitions.kt`, `.../workflow/web/WorkflowDefinitionController.kt`, `.../workflow/service/WorkflowService.kt`, `factory/factory-service/openapi/factory-authoring-http-api.yaml`, and the sibling `factory-workstream` / `factory-worker` skills for the source contracts.

## Sharing a registry workflow in a repository

Factory reads definitions from the registry AND from repository files (see `factory/workflows/README.md`), but only ever writes to the registry. In a repository, the identity of a definition is its content (`workflowType` + `version`), not its path: every `*.json` under `<configDir>/factory/workflows/` (up to 3 levels deep) is read. The recommended layout is the latest version in `factory/workflows/<workflowType>.json` and older versions in `factory/workflows/<workflowType>/<version>.json`.

To share a registry workflow with a repository: read it with `FACTORY_AUTHORING__get_definition`, then write its `definition` object unchanged:

- **First version of a type**: write it to `factory/workflows/<workflowType>.json`.
- **New version of an existing type**, in this order: 1) copy `<workflowType>.json` unchanged to `<workflowType>/<current version>.json`; 2) edit `<workflowType>.json`: set the new `version`, then apply the requested changes. Between the two steps both files hold the same content, which is not an error.
- **Never edit a published version in place**: neither a `<workflowType>/<version>.json`, nor `<workflowType>.json` without a new `version`.

Check each file with `FACTORY_AUTHORING__validate_definition` (the returned `definitionHash` must equal the registry one when sharing a registry workflow), open a pull request, and once merged update the checkout of the namespace so the catalog sees it (no cache). A file with the same type and version as a registry entry but different content is a conflict, never an overwrite: publish changes as a new version. Two repository files with the same type and version but different content are both refused (`WORKFLOW_FILE_DUPLICATE_IDENTITY`).
