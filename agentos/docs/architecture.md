# AgentOS Architecture

## Module Structure

AgentOS is split into two Gradle modules within a composite build:

- **`agentos-sdk`** — plugin contract: interfaces, domain models, HTTP API DTOs — no Spring dependency
- **`agentos-service`** — Spring Boot application: orchestration, REST API, plugin loading

The SDK is the stable public API. Plugins depend only on `agentos-sdk` (via `compileOnly`). The service depends on both.

## Package Map (`agentos-service`)

| Package | Responsibility |
|---|---|
| `agent` | `AgentService` / `AgentRegistry` / `AgentDiscoveryService` — runtime agent lifecycle |
| `aiModel` | `AiModelRegistry` / `AiModelDiscoveryService` — AI model configuration registry; `ModelResolver` — model + provider (with user overlays) for a namespace, shared by agent resolution and the generation features |
| `aiProvider` | `AiProviderRegistry` / `AiProviderDiscoveryService` — AI provider registry |
| `caseFlow` | `Case` / `CaseService` / `CaseController` — case (conversation) lifecycle |
| `caseEvent` | `CaseEvent` subtypes, emitter, SSE controller — event streaming |
| `chat` | `ChatClientProvider` / `ChatModelFactory` — Spring AI client construction |
| `configAgent` | Built-in `AGENTOS_CONFIG` integration: read and propose tools, frozen plans, server-side apply (see `config-agent.md`) |
| `entity` | `EntityController` — abstract CRUD base for all REST resources |
| `generation` | `StructuredLlmClient` — one-shot, non-streaming LLM call returning a small JSON object, run on a bounded dispatcher (`agentos.generation.max-concurrent-calls`) with a timeout (`agentos.generation.timeout-seconds`); shared by the proposal-only generation features (loop-config search block, scheduled-prompt proposal) |
| `namespace` | `Namespace` / `NamespaceController` — multi-tenancy grouping |
| `plugin` | `PluginService` — PF4J plugin loading and management |
| `retention` | `CaseRetentionPurge` / `CaseRetentionJob` — the optional daily purge of the cases nobody touched (`agentos.retention.*`, off by default); `CaseHardDeleter` (in `caseFlow`) does the erasing (see `data-retention.md`) |
| `tool` | `ToolRegistry` / `ToolExecutorService` / `ToolController` — tool registry and execution |
| `version` | `VersionController` — read-only release version of the running service, from Spring Boot build info |

## Package Map (`agentos-sdk`)

### Domain and plugin contract

| Package | Responsibility |
|---|---|
| `agent` | `Agent`, `AgentDefinition`, `AgentPlugin`, `AgentStatus` — plugin contract for agents |
| `aiProvider` | `AiProvider`, `AiModel`, `AiModelPlugin`, `AiProviderPlugin`, `AiApiType` |
| `caseEvent` | `CaseEvent` sealed hierarchy with all subtypes, `MessageContent` |
| `caseFlow` | `CaseStatus` enum |
| `entity` | `Entity`, `EntityMetadata`, `EntityService`, `EntityRepository`, `InMemoryEntityRepository` |
| `feedback` | `Feedback` domain entity |
| `tool` | `StandardTool`, `BlockingTool`, `ToolPlugin`, `ToolExecutionResult` |
| `actor` | `Actor`, `ActorRole` |

### HTTP API DTOs and contracts (`api.*`)

The `api.*` packages define the canonical HTTP contract for AgentOS: both the method
signatures (`*Api` interfaces) and the data types (`*Dto` classes) used as request
bodies and responses.

**SDK dependencies are intentionally minimal** — no Spring MVC annotations of any kind:
- `jakarta.validation.api` (`compileOnly`) — `@NotBlank`, `@NotNull`, `@Size`, etc.
  on DTO fields. Shared constraints benefit both the service (Bean Validation) and
  consumers that choose to apply them client-side.
- `swagger-annotations` (`compileOnly`) — `@Schema` on DTO fields for OpenAPI spec
  quality. Never bundled.

**Two sides implement the same interface independently:**
- `agentos-service` controllers implement the `*Api` interface and own all Spring MVC
  annotations (`@RestController`, `@RequestMapping`, `@PostMapping`, `@PreAuthorize`,
  etc.) locally on the controller class and its methods.
- External consumers (e.g. whoz Copilot) implement the same `*Api` interface as a
  Feign client, adding their own `@FeignClient`, routing annotations, and client
  configuration. AgentOS does not prescribe client technology or configuration.

Because routing annotations live exclusively on the controller (never on the interface
or on `EntityController`), Spring MVC cannot register duplicate routes regardless of
how many base classes or interfaces a controller inherits from.

**Exception: `suspend` generation endpoints are not part of any `*Api` interface.**
`POST /api/agent-configs/{id}/loop-config/generate` exists only on its controller (and in the OpenAPI spec). It is
`suspend`, because it waits on LLM calls, and a `suspend` method in an `*Api` interface would force every Feign
implementor to be coroutine-aware. Its DTOs still live in `api.*`; consumers call it through the generated client or
declare the method on their own Feign interface. `AgentConfigApi.getDefinition` predates this rule and stays `suspend`.

`POST /api/scheduled-prompts/generate` is the opposite choice: it is part of `ScheduledPromptApi` so that Feign
consumers can call it, and is therefore a blocking method. The controller runs the generation service with
`runBlocking`, which holds the request thread for the chained LLM calls (each one bounded by the generation timeout).

| Package | Responsibility |
|---|---|
| `api.agentConfig` | `AgentConfigDto`, `AgentConfigSearchRequest`, `AgentDefinitionDto` — HTTP DTOs for `/api/agent-configs` |
| `api.aiProvider` | `AiProviderDto`, `AiModelDto` — HTTP DTOs for `/api/ai-providers` and `/api/ai-models` |
| `api.case` | `CaseDto`, `AddMessageRequest`, `ListByUserInNamespaceRequest` — HTTP DTOs for `/api/cases` |
| `api.common` | `GetByIdsRequest` — shared request body for all `POST /by-ids` endpoints |
| `api.configChange` | `ConfigChangeApi`, `ConfigChangeViewDto`, `ConfigChangeReportDto`, `ConfigChangeApplyRequest`, `ConfigChangeRejectRequest`, the operation/result DTOs (`ConfigOperationViewDto`, `ConfigFieldChangeDto`, `ConfigSecretInputDto`, `ConfigOperationResultDto`) and their enums — HTTP contract for `/api/cases/{caseId}/config-changes` |
| `api.feedback` | `FeedbackDto`, `FeedbackInput` — HTTP DTOs for `/api/feedbacks` |
| `api.integrationConfig` | `IntegrationConfigDto`, `IntegrationTypeDescriptor` — HTTP DTOs for `/api/integration-configs` and `/api/integration-types` |
| `api.namespace` | `NamespaceDto`, `NamespaceListItem`, `NamespaceUserListItem`, `NamespaceRoleEntry`, `SyncUserRolesRequest`, `NamespaceAgentDeployRequest` — HTTP DTOs for `/api/namespaces` |
| `api.user` | `UserDto`, `GroupsByExternalIdsRequest` — HTTP DTOs for `/api/users` |
| `api.userGroup` | `UserGroupSummary`, `UserGroupSearchResult`, `UserGroupCreateRequest`, `UserGroupUpdateRequest` — HTTP DTOs for `/api/user-groups` |

## Case summary

Each top-level case carries a short summary (`Case.summary`, exposed read-only as `summary` in the REST `Case`) so that an older case can be found again: the case search of the UI matches the title, the id **and** the summary, and the summary is shown as the row tooltip and, while a search is active, as a one-line subtitle under the title. Written by `CaseSummaryService` (package `caseFlow`), it is generated from the conversation, never typed by a user: `PUT /api/cases/{id}` and create ignore it.

**When it is generated.** `CaseServiceImpl` considers a refresh each time a case turn ends (status `IDLE`, same spot as the automatic title). It launches one in the background when:

- the case is top-level: **sub-cases (delegations) are excluded**, their parent's summary covers the work;
- at least one agent turn has finished (`AgentFinishedEvent`), so the first summary already sees the agent's first answer;
- and either the case has no summary yet, or at least **3 user messages** came in since the last one (`Case.summaryMessageCount` stores how many user messages the last summary covered; the threshold is `SUMMARY_REFRESH_USER_MESSAGES`).

A case is never summarized twice at once. When the summary is stored, the namespace case-list stream (`namespace-case-list-updated`) is signalled, so open drawers reload their list and show the new summary without a refresh.

**Model and size.** It is the same cheap path as the automatic title: a utility call (`forUtilityCall()`, reasoning effort capped at low) on the **default AI model of the namespace**. The input is the previous summary (so the model updates it instead of starting over) plus the last 12 user and agent text messages, each cut to 1,000 characters, **8,000 characters in total** (the oldest messages are dropped first; images and tool traffic are not sent). The prompt asks for 2 to 3 factual sentences, about 400 characters, in the language of the conversation; the stored text is trimmed and capped at **500 characters**.

**Cost.** About one small utility call per 3 user messages of a case, plus one after its first agent turn: at most roughly 2,500 input tokens and 150 output tokens each, whatever the length of the conversation. Nothing is spent on sub-cases, on cases that never got an agent answer, or on a namespace with no default model.

**Failures.** There is no fallback text, unlike the title: with no default model, no provider, a blank answer or a failed call, nothing is written, the previous summary (if any) stays and the next eligible turn tries again.

**Disabling.** Set `agentos.case.summary-enabled: false` (environment variable `AGENTOS_CASE_SUMMARY_ENABLED=false`), read at startup. No new summary is generated; existing ones are kept and stay searchable.

**Not context compaction.** The summary is a label for humans and for search. It is never sent back to the agent's model and is unrelated to the context compaction planned in #1285, whose summary is written for the model; the two stay separate, even if some generation code is shared later.

## Permission model: roles and actions

A user holds at most **one** of three relations on an entity: `ADMIN`, `MAINTAINER` or `MEMBER` (`PermissionRelation`; swapped on a role change, never stacked, so the `[:WATCHES]` edge of favorites and read marks survives). A super-admin (`User.isAdmin`) bypasses every check. `MAINTAINER` exists on **namespaces only**: cases, projects and user groups keep ADMIN/MEMBER, and granting it anywhere else is refused with 422 before any write.

Roles form a ladder, Member < Maintainer < Admin < Super Admin, each inheriting the one below. Each `Action` maps to the weakest relation allowed (`Action.minimumRelation`, the single mapping used by `PermissionServiceImpl`):

| Action | Minimum relation | Meaning |
|---|---|---|
| `READ` | MEMBER | view |
| `MAINTAIN` | MAINTAINER | configure a namespace's shared content |
| `WRITE`, `DELETE` | ADMIN | administer; unchanged |

On platform scope (no namespace) `MAINTAIN` is super-admin only, like `WRITE`.

| Capability | Member | Maintainer | Admin | Super Admin |
|---|---|---|---|---|
| Create, edit, delete, publish, export agents, prompts, skills, scheduled prompts (pause, resume, run now) | no | yes | yes | yes |
| Namespace exchange files (shared folder), manifest `READ_WRITE` | no | yes | yes | yes |
| Tool testing console | no | yes | yes | yes |
| Deploy or undeploy an agent | no | no | yes | yes |
| Integrations, auth settings, AI providers and models, user groups | no | no | yes | yes |
| Members and roles, namespace settings, git link, usage and cost, case starter | no | no | yes | yes |
| Other users' cases | no | no | transitive READ/WRITE | yes |
| `{{NAMESPACE_EXCHANGE}}` token | no | no | yes | yes |

A Maintainer gets no transitive access to owner-private entities: they see only their own cases (the case list takes the filtered path, not the admin fast path).

Accepted limitations: a Maintainer cannot test an agent in a namespace they do not administer until an Admin deploys it; integrations using `{{NAMESPACE_EXCHANGE}}` are dropped for them; the tool console runs any tool an Admin provisioned; their edits to deployed agents and prompts, and their shared scheduled prompts, apply to every user the agent is deployed to, Admins included.

**Role label from the relation.** Anything that reports a role (`GET /api/namespaces`, the members listing, the config agent's `namespaceRole`) reads the actual relation (`PermissionService.listRelationsForUser` / `listUsersWithPermission`), never a READ/WRITE set: a Maintainer holds READ and MAINTAIN, and no set difference tells them from a Member or an Admin.

**Granting.** `PATCH /api/namespaces/{id}/members` is the only endpoint accepting `MAINTAINER` (`null` revokes whatever is held); it stays an Admin/Super Admin action, so a Maintainer cannot grant or revoke any role, their own included, and the zero-admin guard never counts a Maintainer. The per-role endpoints (`PUT/DELETE .../admins|members/{id}`) stay ADMIN/MEMBER; their grants swap the other relations, and `DELETE .../members/{id}` does not remove a Maintainer.

**External sync** (`POST /api/namespaces/update-roles-by-external-id`, super-admin): omitted revokes; `ADMIN` promotes from any lower role; `MAINTAINER` sets exactly Maintainer; `MEMBER` demotes an admin but **leaves a Maintainer as is**. Sync can therefore never demote a Maintainer to Member. It writes through the swapping `grantPermission`.

**Cypher.** Every query ending on a Namespace edge traverses `[:ADMIN|MAINTAINER|MEMBER]` for READ, `[:ADMIN|MAINTAINER]` for MAINTAIN and `[:ADMIN]` for WRITE/DELETE; case, project and user-group queries stay `ADMIN|MEMBER`. Alternation is always written in the pattern, never `type(r) IN [...]` (see the header of `PermissionNodeNeo4jRepository`).

**Personal overlays.** A personal `user x namespace` row (an entity with a `userId`, linked `BELONGS_TO` the namespace: Prompt, ScheduledPrompt, AiProvider, IntegrationConfig, AuthSetting, AiModel) is reached through a namespace `MAINTAINER` or `MEMBER` edge only when it is shared (no `userId`) or the caller's own. Namespace ADMINs and super-admins reach every row. The rule lives in the namespace-edge branch of the READ and MAINTAIN queries, so it applies to the permission-graph checks (`GET` by id, `POST /by-ids` and the MAINTAIN gates) of every type that carries a `userId`. This is a behaviour change for existing Members too: a Member no longer reaches another user's personal row by id. `AiModel` listings are not filtered by it (deliberate, see `AiModelServiceImpl.create`).

## Case without delegation

`Case.delegation` (`delegation` on `POST /api/cases`, create only, default `true`) decides whether the agents of a case may delegate. With `false`, `CaseServiceImpl.runAgent` passes no `SubCaseManager` to agent resolution, and `AgentServiceImpl.buildDelegationTools` then builds no `DelegationTool` for any agent of the case, whatever its `subAgents`; for an agent whose `subAgents` is not empty it returns instead a short *Delegation disabled* block for the instructions. The block only removes the capability, it does not narrow the work: the scope stays the one of the agent and of its task, so the agent does itself, with its own tools, what belongs to its mission (research it would have delegated, for example). It must not work around the restriction (another way to start an agent or a case), and it reports the part that only another agent could do instead of skipping it silently. `true` grants nothing beyond each agent's own `subAgents`.

- Read at the start of each agent run, like `modelName` and `reasoningEffort`. It cannot be changed after creation: `PUT /api/cases/{id}` ignores it.
- Sub-cases do not inherit it: a case without delegation starts none through the delegation tool.
- Stored on the node only when `false`, so a case created before the setting reads as `true`.
- Who uses it: the Factory sends `false` on the cases it creates unless the agent step declares `responsibility.delegation: true` (opt-in per step, **beta**). The default is no delegation because the Factory follows the events of its own cases only, and a delegated sub-case would be work out of its sight. The agents keep their `subAgents` for free use outside workflows.
- Beta limit of the Factory opt-in: the activity of a sub-case is relayed to its parent only in memory (`CaseRuntime.recordActivity`, no event), so it does not reach the SSE stream the Factory follows and does not renew the inactivity budget of the step. A long delegation without any event in the step case can make the Factory stop the step. Lifting the beta needs that activity to be observable on the parent stream.
- Not covered: `FreeCaseStarter` (integration `CASE`) still starts independent cases. It is granted per agent, on purpose.

## Namespace deployment of an agent

An agent is deployed directly on its namespace when an edge `(a:AgentConfig)-[:DEPLOYED_TO]->(n:Namespace)` exists. Resolution (`findDeployedByNamespaceIdAndUserId`) then offers the agent to every member of the namespace, whatever their user groups. An agent defined in a file of the namespace (`isFilesystemOnly`) is implicitly deployed and has no edge.

Two entry points write the edge, both ending in `NamespaceService.deployAgents` / `undeployAgents`: the batch endpoints `POST /api/namespaces/{id}/deploy-agents` and `/undeploy-agents`, and the optional field `deployedOnNamespace` of `AgentConfigDto`, on `/api/agent-configs`.

The config agent reaches these entry points, and the undeployment of `POST /{id}/disable`, only when `agentos.config-agent.allow-agent-deployment` is `true` (see `config-agent.md`); an admin's manual changes never read that setting.

Rules of the field:

- Read on every response for a namespace agent, `null` for a platform agent (which can be deployed on many namespaces, so a single value has no meaning).
- Create: deploys only when `true` and `enabled` is `true`; absent or `false` does not deploy. Sending `true` needs Namespace WRITE even for a disabled agent, checked before the agent is created.
- Update: `true` deploys, `false` undeploys, absent (`null`) keeps the current state, so a client that does not know the field cannot erase a deployment.
- A disabled agent is never left deployed: a save whose resulting `enabled` is `false`, and `POST /{id}/disable`, undeploy it. Enabling, by `PUT` or by `POST /{id}/enable`, never deploys it again: it stays undeployed until an admin deploys it.
- Changing the value needs Namespace WRITE (namespace ADMIN), else 403 (`AccessDeniedException`), checked before any write. Sending the current value back needs nothing more than the `PUT` itself.
- Only an explicit deploy or undeploy through `deployedOnNamespace` is Admin only: disabling or deleting a deployed agent, by a Maintainer or an Admin, undeploys it as a side effect.
- Every actual change writes one `INFO` line `[AgentConfig] user <id> changed namespace deployment of agent <id> in namespace <id>: <old>-><new> at <instant>`, ids only. AgentOS has no audit store: this line is the audit trail. The batch endpoints write none.

## Case listing and the namespace setting for admins

Three endpoints list the cases of a namespace, with different reach (none of them changed by the setting below):

- `GET /api/cases/by-parentId/{id}/mine`: only the cases the caller has a direct ADMIN or MEMBER relation on. It is the default source of the case list, and every case it returns can be starred.
- `GET /api/cases/by-parentId/{id}`: a namespace ADMIN gets every case of the namespace (unfiltered fast path); anyone else, a namespace Maintainer included, gets the cases they can read.
- Opening a case by id is gated by Case READ, which includes namespace-ADMIN transitivity.

**Namespace setting `adminCaseListing`.** It decides which cases the administrators of a namespace see in their case list. Members always see only their own. It is only a list feature: it grants nothing and removes nothing, who may read which case is decided by the permission model alone.

| Value | Administrators see |
|---|---|
| `OWN` | their own cases, through `/mine`, like members |
| `SWITCH` | their own cases, with a compact *Mine / All* switch to see all the cases of the namespace through `GET /api/cases/by-parentId/{id}` |
| `ALL` | all the cases of the namespace, through `GET /api/cases/by-parentId/{id}`, without a switch |

- Resolution: `Namespace.adminCaseListing ?: agentos.case.admin-case-listing-default` (`NamespaceService.resolveAdminCaseListing`). `null` on the namespace means *inherit*.
- Platform default: `agentos.case.admin-case-listing-default`, environment variable `AGENTOS_CASE_ADMIN_CASE_LISTING_DEFAULT`, **`OWN`** unless set to `SWITCH` or `ALL`. Read at startup; any other value stops the startup.
- Who sets the namespace value: any namespace ADMIN (PUT `/api/namespaces/{id}`), in the namespace settings form (*Cases visible to admins*), or the configuration agent (`adminCaseListing` on a namespace). Unlike `sharedExchangePath`, it is not a host-level decision.
- What the UI reads: `GET /api/namespaces` carries the resolved value as `adminCaseListingEffective` (read-only), next to the caller's `role`. It applies only to a caller whose role is `ADMIN` or `SUPER-ADMIN` (never `MAINTAINER`). The raw override is on `GET /api/namespaces/{id}` as `adminCaseListing`.
- In the *all* listing, a case the caller has no direct relation on comes without a `role`: it can be opened, but the list offers no star (the server answers 409), rename, stop or delete (those need a direct ADMIN relation). Live list updates follow the listing in force, and a namespace switch or a change of the setting recomputes it.
