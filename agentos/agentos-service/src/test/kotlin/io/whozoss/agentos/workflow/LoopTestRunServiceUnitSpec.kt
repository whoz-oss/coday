package io.whozoss.agentos.workflow

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentLoop
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.casePlugin.CaseStarterOutput
import io.whozoss.agentos.casePlugin.CaseStarterRefusedException
import io.whozoss.agentos.casePlugin.CaseStarterService
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.delegation.SubCaseManager
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.scheduledPrompt.InMemoryScheduledPromptUserRunRepository
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.coRunCatching
import java.util.UUID

/**
 * Unit tests for [LoopTestRunService], the simulation of a loop run, and its **parity** with the real run
 * ([LoopWorkflowRunnerService]): both run against the same world, built by [Fixture], whose start tool applies the
 * real [CaseStarterService] rules.
 *
 * **The world**: a loop user who administers the namespace and is the only user the loop agent is deployed to; end
 * users made by `knownUser`, who read the namespace and have the agent `Reporter` unless said otherwise; a search tool
 * `SearchItems` answering pages of `entity -> end user` items. What the simulation wrote is read back from `stored`
 * (the events), `created`, `updated`, `deleted` (the cases) and `granted` (the permissions).
 */
class LoopTestRunServiceUnitSpec :
    StringSpec({

        val objectMapper = ObjectMapper().registerKotlinModule()
        val namespaceId: UUID = UUID.randomUUID()
        val agentConfigId: UUID = UUID.randomUUID()
        val promptContent = "Review this item."

        val loopUser = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "loop-user", email = "loop-user@example.com")
        val caller = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "caller", email = "caller@example.com")

        val flowConfiguration: JsonNode =
            objectMapper.readTree(
                """{"search": {"tool": "SearchItems", "params": {"filter": ["open"]}}, "act": {"agentName": "Reporter"}}""",
            )

        fun runRequest(
            flow: JsonNode = flowConfiguration,
            name: String? = "Weekly report",
        ) = LoopTestRunRequest(
            namespaceId = namespaceId,
            callerUserId = caller.id,
            agentConfigId = agentConfigId,
            promptContent = promptContent,
            flowConfiguration = flow,
            name = name,
        )

        class Fixture(
            maxItems: Int = 50,
            maxPages: Int = 20,
            deployedUserIds: Set<UUID> = setOf(loopUser.id),
            mode: ExecutionMode = ExecutionMode.LOOP,
            agentExists: Boolean = true,
        ) {
            val created = mutableListOf<Case>()
            val updated = mutableListOf<Case>()
            val deleted = mutableListOf<UUID>()
            val stored = mutableListOf<CaseEvent>()
            val granted = mutableListOf<Triple<String, EntityType, PermissionRelation>>()

            /** The end users the start tool stand-in was asked to start a case for. */
            val starterCalls = mutableListOf<String>()
            val limits = LimitsConfigProperties(agentLoopMaxItems = maxItems, agentLoopMaxPages = maxPages)

            val userService = mockk<UserService>()
            val agentConfigService = mockk<AgentConfigService>()
            val permissionService = mockk<PermissionService>()
            val agentService = mockk<AgentService>()
            val caseService =
                mockk<CaseService> {
                    every { create(any()) } answers { firstArg<Case>().also { created += it } }
                    every { update(any()) } answers { firstArg<Case>().also { updated += it } }
                    every { delete(any()) } answers { deleted += firstArg<UUID>(); true }
                    every { findActiveRuntime(any()) } returns null
                }
            val caseEventService =
                mockk<CaseEventService> {
                    every { create(any()) } answers { firstArg<CaseEvent>().also { stored += it } }
                }
            val caseStarterService =
                CaseStarterService(
                    caseService = caseService,
                    userService = userService,
                    agentConfigService = agentConfigService,
                    permissionService = permissionService,
                    userSessionContextResolver = UserSessionContextResolver(),
                )
            val service =
                LoopTestRunService(
                    objectMapper = objectMapper,
                    userService = userService,
                    limitsConfig = limits,
                    agentConfigService = agentConfigService,
                    agentService = agentService,
                    subCaseManager = mockk<SubCaseManager>(),
                    userRunRepository = InMemoryScheduledPromptUserRunRepository { _, _ -> deployedUserIds },
                    caseStarterService = caseStarterService,
                    caseService = caseService,
                    caseEventService = caseEventService,
                    permissionService = permissionService,
                )

            /** The tools the resolved loop agent has. */
            var tools: List<StandardTool<*>> = emptyList()

            /** What resolving the loop agent does; throws to simulate a failure. */
            var resolveFailure: Throwable? = null

            init {
                every { agentConfigService.findById(agentConfigId) } returns
                    AgentConfig(
                        metadata = EntityMetadata(id = agentConfigId),
                        namespaceId = namespaceId,
                        name = "LoopAgent",
                        executionMode = mode,
                        enabled = true,
                    ).takeIf { agentExists }
                every { userService.findById(loopUser.id) } returns loopUser
                every { userService.findByExternalId(loopUser.externalId) } returns loopUser
                every { userService.findByExternalId("ghost") } returns null
                every { permissionService.grantPermission(any(), any(), any(), any()) } answers {
                    granted += Triple(firstArg<String>(), secondArg<EntityType>(), arg<PermissionRelation>(3))
                }
                permission(loopUser, Action.READ, true)
                permission(loopUser, Action.WRITE, true)
                coEvery { agentService.findAgentByName(any(), any(), any()) } answers {
                    resolveFailure?.let { throw it }
                    AgentLoop(
                        metadata = EntityMetadata(id = agentConfigId),
                        name = "LoopAgent",
                        objectMapper = objectMapper,
                        runner = mockk<LoopWorkflowRunnerService>(),
                        resolvedTools = tools,
                        triggerUser = loopUser,
                    )
                }
            }

            private fun permission(
                user: User,
                action: Action,
                allowed: Boolean,
            ) {
                every {
                    permissionService.hasPermission(user.id.toString(), EntityType.NAMESPACE, namespaceId.toString(), action)
                } returns allowed
            }

            /** An end user who reads the namespace; the agent `Reporter` is deployed to them unless [deployed] is false. */
            fun knownUser(
                externalId: String,
                deployed: Boolean = true,
                readsNamespace: Boolean = true,
            ): User {
                val user = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = externalId, email = "$externalId@example.com")
                every { userService.findByExternalId(externalId) } returns user
                every { userService.findById(user.id) } returns user
                permission(user, Action.READ, readsNamespace)
                permission(user, Action.WRITE, false)
                every { agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, user.id, any()) } returns
                    if (deployed) listOf(AgentConfig(namespaceId = namespaceId, name = "Reporter")) else emptyList()
                return user
            }

            /** Stands in for the start tool: applies the decision rules of the real one, starts nothing. */
            val starterTool: StandardTool<*> =
                mockk<StandardTool<*>>().also { tool ->
                    every { tool.name } returns "FreeCaseStarterForUser"
                    coEvery { tool.executeWithJson(any(), any()) } answers {
                        val input = objectMapper.readTree(firstArg<String>())
                        val context = secondArg<ToolContext>()
                        starterCalls += input["userId"].asText()
                        try {
                            caseStarterService.checkCanStart(
                                callerUserId = checkNotNull(context.userId),
                                namespaceId = context.namespaceId,
                                targetUserId = UUID.fromString(input["userId"].asText()),
                                agentName = input["agentName"].asText(),
                            )
                            val id = UUID.randomUUID()
                            ToolExecutionResult.success(
                                "Case $id started.",
                                structuredOutput = objectMapper.valueToTree(CaseStarterOutput(caseId = id)),
                            )
                        } catch (refusal: CaseStarterRefusedException) {
                            ToolExecutionResult.error(refusal.message, errorType = refusal.reason.name)
                        }
                    }
                }

            /** A search tool answering each call with [respond], given the cursor it received (null on the first page). */
            fun searchTool(respond: (cursor: String?) -> ToolExecutionResult): StandardTool<*> =
                mockk<StandardTool<*>>().also { tool ->
                    every { tool.name } returns "SearchItems"
                    coEvery { tool.executeWithJson(any(), any()) } answers {
                        respond(objectMapper.readTree(firstArg<String>()).get("next")?.takeIf { !it.isNull }?.asText())
                    }
                }

            /** A page of items, each `entity id to end user external id` (null: an item without target user). */
            fun page(
                vararg items: Pair<String, String?>,
                next: String? = null,
            ): ToolExecutionResult =
                ToolExecutionResult(
                    output = "page",
                    success = true,
                    structuredOutput =
                        objectMapper.valueToTree(
                            mapOf(
                                "data" to
                                    items.map { (entityId, userExternalId) ->
                                        mapOf(
                                            "entityType" to "ITEM",
                                            "entityId" to entityId,
                                            "targets" to userExternalId?.let { listOf(mapOf("entityType" to "User", "entityId" to it)) },
                                        )
                                    },
                                "metadata" to mapOf("totalCount" to items.size, "next" to next),
                            ),
                        ),
                )

            suspend fun simulate(
                search: StandardTool<*>,
                withStarter: Boolean = true,
                request: LoopTestRunRequest = runRequest(),
            ): LoopTestRunResult {
                tools = if (withStarter) listOf(search, starterTool) else listOf(search)
                return service.run(request)
            }

            fun completed(result: LoopTestRunResult): LoopRunOutcome.Completed = result.outcome.shouldBeInstanceOf<LoopRunOutcome.Completed>()
        }

        // -------------------------------------------------------------------------
        // The result: counts, nothing started
        // -------------------------------------------------------------------------

        "counts what would start, and folds no matching user and no agent access into one count, as the real run does" {
            val f = Fixture()
            listOf("user-a", "user-c").forEach { f.knownUser(it) }
            f.knownUser("user-b", deployed = false)
            f.knownUser("user-d", readsNamespace = false)
            val search =
                f.searchTool {
                    f.page("e1" to "user-a", "e2" to "user-b", "e3" to "ghost", "e4" to null, "e5" to "user-c", "e6" to "user-d")
                }

            val outcome = f.completed(f.simulate(search))

            outcome.started shouldBe 2
            // two entities without a matching user (ghost, no target) + one user without the agent
            outcome.noAgentAccess shouldBe 3
            outcome.failed shouldBe 1
            outcome.returned shouldBe 6
            outcome.isSimulation shouldBe true
            outcome.startedCaseIds.shouldBeEmpty()
            val summary = outcome.summary()
            summary shouldContain "Would start 2 case(s) with 'Reporter' out of 6 entity/entities returned by 'SearchItems' over 1 page(s)"
            summary shouldContain "Refused, user cannot access 'Reporter': 3"
            summary shouldNotContain "no matching user"
            summary shouldContain "Refused for another reason, the start would fail: 1"
            summary shouldContain "entity 'e1' for user"
            summary shouldContain "cannot be predicted by a simulation"
            summary shouldNotContain "Started"
        }

        "starts nothing: no case is started, no message is sent, no user context is asked" {
            val f = Fixture()
            f.knownUser("user-a")

            f.simulate(f.searchTool { f.page("e1" to "user-a") })

            // The start tool is never executed: the simulation applies its rules, it does not call it.
            f.starterCalls.shouldBeEmpty()
            verify(exactly = 0) { f.caseService.addMessage(any(), any(), any(), any(), any()) }
            f.created.size shouldBe 1
        }

        "only the first 10 would-start entities are listed, the others are counted" {
            val f = Fixture()
            val ids = (1..12).map { "user-$it" }
            ids.forEach { f.knownUser(it) }

            val outcome = f.completed(f.simulate(f.searchTool { f.page(*ids.map { "e-$it" to it }.toTypedArray()) }))

            outcome.started shouldBe 12
            outcome.summary() shouldContain "... and 2 more"
        }

        // -------------------------------------------------------------------------
        // Limits: those of a real run, unchanged
        // -------------------------------------------------------------------------

        "decides on at most agentLoopMaxItems entities and reports the others as over the limit" {
            val f = Fixture(maxItems = 2)
            listOf("user-a", "user-b", "user-c").forEach { f.knownUser(it) }

            val outcome = f.completed(f.simulate(f.searchTool { f.page("e1" to "user-a", "e2" to "user-b", "e3" to "user-c") }))

            outcome.started shouldBe 2
            outcome.overLimit shouldBe 1
            outcome.summary() shouldContain "over the limit of 2"
        }

        "stops fetching at agentLoopMaxPages, calling the search tool directly" {
            val f = Fixture(maxPages = 2)
            f.knownUser("user-a")
            var calls = 0
            val search =
                f.searchTool {
                    calls++
                    f.page("e$calls" to "user-a", next = "cursor-$calls")
                }

            val outcome = f.completed(f.simulate(search))

            calls shouldBe 2
            outcome.pages shouldBe 2
            outcome.searchStop shouldBe SearchStop.MAX_PAGES
            outcome.summary() shouldContain "limit of 2 page(s) per run"
        }

        // -------------------------------------------------------------------------
        // The case it writes
        // -------------------------------------------------------------------------

        "writes one case that looks like the parent case of a real run, finished IDLE, administered by the caller" {
            val f = Fixture()
            f.knownUser("user-a")

            val result = f.simulate(f.searchTool { f.page("e1" to "user-a") })

            val case = f.created.single()
            case.namespaceId shouldBe namespaceId
            case.title shouldContain "Test run"
            case.title shouldContain "Weekly report"
            case.scheduledPromptId shouldBe null
            result.caseId shouldBe case.id
            f.updated.single().status shouldBe CaseStatus.IDLE
            f.granted shouldBe listOf(Triple(caller.id.toString(), EntityType.CASE, PermissionRelation.ADMIN))

            val messages = f.stored.filterIsInstance<MessageEvent>()
            val first = messages.first()
            first.actor.role shouldBe ActorRole.USER
            first.actor.id shouldBe loopUser.id.toString()
            (first.content.single() as MessageContent.Text).content shouldBe "@LoopAgent $promptContent"
            // the flow configuration travels as the scheduler hands it over: act.prompt is the prompt content
            val flow = first.sessionContext!!["flowConfiguration"] as Map<*, *>
            (flow["act"] as Map<*, *>)["prompt"] shouldBe promptContent
            (flow["act"] as Map<*, *>)["agentName"] shouldBe "Reporter"

            val request = f.stored.filterIsInstance<ToolRequestEvent>().single()
            val response = f.stored.filterIsInstance<ToolResponseEvent>().single()
            request.toolName shouldBe "SearchItems"
            response.toolRequestId shouldBe request.toolRequestId
            response.success shouldBe true

            val summary = messages.last()
            summary.actor.role shouldBe ActorRole.AGENT
            (summary.content.single() as MessageContent.Text).content shouldContain "Would start 1 case(s)"
            f.stored.last().shouldBeInstanceOf<AgentFinishedEvent>()
            // read back ordered by timestamp: strictly increasing
            f.stored.map { it.timestamp }.zipWithNext().all { (a, b) -> a < b } shouldBe true
            f.stored.all { it.caseId == case.id && it.namespaceId == namespaceId } shouldBe true
        }

        "the title falls back to the prompt content when no name is given" {
            val f = Fixture()

            f.simulate(f.searchTool { f.page() }, request = runRequest(name = null))

            f.created.single().title shouldContain promptContent
        }

        "a failing search is written in the case as a warning, with a case that still finishes" {
            val f = Fixture()

            val result = f.simulate(f.searchTool { ToolExecutionResult(output = "backend down", success = false) })

            result.outcome.shouldBeInstanceOf<LoopRunOutcome.Aborted>().reason shouldContain "backend down"
            f.stored.filterIsInstance<WarnEvent>().single().message shouldContain "returned a failure"
            f.stored.last().shouldBeInstanceOf<AgentFinishedEvent>()
            f.updated.single().status shouldBe CaseStatus.IDLE
        }

        "a loop agent without the start tool is reported as a run that cannot proceed, before searching" {
            val f = Fixture()
            var searched = false
            val search = f.searchTool { searched = true; f.page() }

            val result = f.simulate(search, withStarter = false)

            result.outcome.shouldBeInstanceOf<LoopRunOutcome.Aborted>().reason shouldContain "'FreeCaseStarterForUser' tool is not available"
            searched shouldBe false
        }

        "a loop agent that cannot be resolved for its user is reported in the case, as tool access problems are" {
            val f = Fixture()
            f.resolveFailure = IllegalStateException("integration not granted")

            val result = f.simulate(f.searchTool { f.page() })

            result.outcome.shouldBeInstanceOf<LoopRunOutcome.Aborted>().reason shouldContain "integration not granted"
            f.stored.filterIsInstance<WarnEvent>().single().message shouldContain "could not be resolved"
        }

        // -------------------------------------------------------------------------
        // Refused before any case exists
        // -------------------------------------------------------------------------

        "refuses a loop agent deployed to no user" {
            val f = Fixture(deployedUserIds = emptySet())

            shouldThrow<UnprocessableEntityException> { f.simulate(f.searchTool { f.page() }) }.message shouldContain "deployed to no user"
            f.created.shouldBeEmpty()
        }

        "refuses a loop agent deployed to several users, as the scheduler does" {
            val f = Fixture(deployedUserIds = setOf(loopUser.id, UUID.randomUUID()))

            shouldThrow<UnprocessableEntityException> { f.simulate(f.searchTool { f.page() }) }.message shouldBe
                "The loop agent reaches 2 users, so the loop would run 2 times. Deploy the loop agent to a single user."
            f.created.shouldBeEmpty()
        }

        "refuses an agent that is not a loop agent" {
            val f = Fixture(mode = ExecutionMode.SIMPLE)

            shouldThrow<UnprocessableEntityException> { f.simulate(f.searchTool { f.page() }) }.message shouldContain "not LOOP"
            f.created.shouldBeEmpty()
        }

        "refuses an unknown agent" {
            val f = Fixture(agentExists = false)

            shouldThrow<ResourceNotFoundException> { f.simulate(f.searchTool { f.page() }) }
            f.created.shouldBeEmpty()
        }

        "refuses a flow configuration that is not a valid loop payload" {
            val f = Fixture()
            val search = f.searchTool { f.page() }

            shouldThrow<UnprocessableEntityException> { f.simulate(search, request = runRequest(flow = objectMapper.readTree("[1]"))) }
                .message shouldContain "JSON object"
            shouldThrow<UnprocessableEntityException> {
                f.simulate(search, request = runRequest(flow = objectMapper.readTree("""{"search": {"tool": " "}, "act": {"agentName": "Reporter"}}""")))
            }.message shouldContain "blank 'search.tool'"
            f.created.shouldBeEmpty()
        }

        "deletes the case when writing it fails" {
            val f = Fixture()
            every { f.caseEventService.create(any()) } throws IllegalStateException("store down")

            shouldThrow<IllegalStateException> { f.simulate(f.searchTool { f.page() }) }

            f.deleted shouldBe listOf(f.created.single().id)
        }

        // -------------------------------------------------------------------------
        // Parity with the real run
        // -------------------------------------------------------------------------

        "parity: the simulation counts what the real run counts, on the same world" {
            val f = Fixture()
            listOf("user-a", "user-c").forEach { f.knownUser(it) }
            f.knownUser("user-b", deployed = false)
            f.knownUser("user-d", readsNamespace = false)
            val search =
                f.searchTool {
                    f.page("e1" to "user-a", "e2" to "user-b", "e3" to "ghost", "e4" to null, "e5" to "user-c", "e6" to "user-d")
                }
            val toolQueue = mockk<LoopToolQueue>()
            coEvery { toolQueue.execute(any(), any(), any()) } coAnswers {
                val run = secondArg<LoopRunContext>()
                firstArg<List<ToolRequestEvent>>().associate { request ->
                    val result =
                        coRunCatching {
                            run.tools.single { it.name == request.toolName }.executeWithJson(
                                request.args,
                                ToolContext(run.namespaceId, loopUser.id, loopUser.externalId, emptyList(), run.agentName),
                            )
                        }.getOrElse { ToolExecutionResult.error(it.message.orEmpty()) }
                    request.toolRequestId to result
                }
            }
            val runner = LoopWorkflowRunnerService(objectMapper, f.userService, f.limits, toolQueue)
            val payload =
                objectMapper.readValue(
                    """{"search": {"tool": "SearchItems", "params": {"filter": ["open"]}}, "act": {"agentName": "Reporter", "prompt": "$promptContent"}}""",
                    AgentLoopPayload::class.java,
                )

            val real =
                runner
                    .run(
                        payload,
                        LoopRunContext(
                            namespaceId = namespaceId,
                            caseId = UUID.randomUUID(),
                            agentName = "LoopAgent",
                            triggerUser = loopUser,
                            tools = listOf(search, f.starterTool),
                            agentId = agentConfigId,
                            runId = UUID.randomUUID(),
                            publishEvent = {},
                        ),
                    ) { true }
                    .shouldBeInstanceOf<LoopRunOutcome.Completed>()
            val simulated = f.completed(f.simulate(search))

            simulated.started shouldBe real.started
            simulated.noAgentAccess shouldBe real.noAgentAccess
            simulated.failed shouldBe real.failed
            simulated.returned shouldBe real.returned
            simulated.overLimit shouldBe real.overLimit
            real.started shouldBe 2
            real.noAgentAccess shouldBe 3
            real.failed shouldBe 1
        }
    })
