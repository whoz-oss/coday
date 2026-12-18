package io.whozoss.agentos.workflow

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentLoop
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.casePlugin.CaseStarterOutput
import io.whozoss.agentos.casePlugin.CaseStarterRefusal
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.delegation.SubCaseManager
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.scheduledPrompt.InMemoryScheduledPromptUserRunRepository
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.api.scheduledPrompt.ScheduledPromptTestRunRequest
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
 * Unit tests for [LoopTestRunService], the run of a loop on a small sample, and its **parity** with the real run
 * ([LoopWorkflowRunnerService]): both run against the same world, built by [Fixture].
 *
 * **The world**: a loop user who is the only user the loop agent is deployed to; end users made by `knownUser`; a
 * search tool `SearchItems` answering pages of `entity -> end user` items; a stand-in of the start tool
 * `FreeCaseStarterForUser` that records each call (`starterCalls`, `starterContexts`) and answers per end user: a case
 * id by default (`startedIds`), a refusal when the user was made without the agent or without access to the namespace.
 * What the test run wrote is read back from `stored` (the events), `created`, `updated`, `deleted` (the cases) and
 * `granted` (the permissions).
 */
class LoopTestRunServiceUnitSpec :
    StringSpec({

        val objectMapper = ObjectMapper().registerKotlinModule()
        val namespaceId: UUID = UUID.randomUUID()
        val agentConfigId: UUID = UUID.randomUUID()
        val promptContent = "Review this item."
        val defaultMaxCases = ScheduledPromptTestRunRequest.DEFAULT_MAX_CASES
        val maxCasesLimit = ScheduledPromptTestRunRequest.MAX_CASES_LIMIT

        val loopUser = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "loop-user", email = "loop-user@example.com")
        val caller = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "caller", email = "caller@example.com")

        val flowConfiguration: JsonNode =
            objectMapper.readTree(
                """{"search": {"tool": "SearchItems", "params": {"filter": ["open"]}}, "act": {"agentName": "Reporter"}}""",
            )

        fun runRequest(
            flow: JsonNode = flowConfiguration,
            name: String? = "Weekly report",
            maxCases: Int? = null,
        ) = LoopTestRunRequest(
            namespaceId = namespaceId,
            callerUserId = caller.id,
            agentConfigId = agentConfigId,
            promptContent = promptContent,
            flowConfiguration = flow,
            name = name,
            maxCases = maxCases,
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

            /** Makes the next [failNextEventWrites] writes of an event fail. */
            var failNextEventWrites = 0

            /** The end users the start tool stand-in was called for, in order, and the context of each call. */
            val starterCalls = mutableListOf<String>()
            val starterContexts = mutableListOf<ToolContext>()

            /** The ids of the cases the start tool stand-in "started", in order. */
            val startedIds = mutableListOf<UUID>()

            /** What the start tool stand-in answers for an end user (by internal id); a started case when absent. */
            val starterAnswers = mutableMapOf<String, ToolExecutionResult>()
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
                    every { create(any()) } answers {
                        if (failNextEventWrites > 0) {
                            failNextEventWrites--
                            throw IllegalStateException("store down")
                        }
                        firstArg<CaseEvent>().also { stored += it }
                    }
                }
            val service =
                LoopTestRunService(
                    objectMapper = objectMapper,
                    userService = userService,
                    limitsConfig = limits,
                    agentConfigService = agentConfigService,
                    agentService = agentService,
                    subCaseManager = mockk<SubCaseManager>(),
                    userRunRepository = InMemoryScheduledPromptUserRunRepository { _, _ -> deployedUserIds },
                    caseService = caseService,
                    caseEventService = caseEventService,
                    permissionService = permissionService,
                )

            /** The tools the resolved loop agent has. */
            var tools: List<StandardTool<*>> = emptyList()

            /** Makes resolving the loop agent fail with this error. */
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

            /**
             * An end user. The start tool stand-in refuses them as the real start does when [readsNamespace] is false
             * (no access to the namespace) or [deployed] is false (the agent is not available to them).
             */
            fun knownUser(
                externalId: String,
                deployed: Boolean = true,
                readsNamespace: Boolean = true,
            ): User {
                val user = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = externalId, email = "$externalId@example.com")
                every { userService.findByExternalId(externalId) } returns user
                every { userService.findById(user.id) } returns user
                when {
                    !readsNamespace ->
                        starterAnswers[user.id.toString()] =
                            ToolExecutionResult.error("No access to the namespace.", errorType = CaseStarterRefusal.TARGET_NO_ACCESS.name)
                    !deployed ->
                        starterAnswers[user.id.toString()] =
                            ToolExecutionResult.error("Agent not available.", errorType = CaseStarterRefusal.AGENT_NOT_AVAILABLE.name)
                }
                return user
            }

            private fun startedCase(): ToolExecutionResult {
                val id = UUID.randomUUID().also { startedIds += it }
                return ToolExecutionResult.success(
                    "Case $id started.",
                    structuredOutput = objectMapper.valueToTree(CaseStarterOutput(caseId = id)),
                )
            }

            /** Stands in for the start tool: records the call and answers per end user. */
            val starterTool: StandardTool<*> =
                mockk<StandardTool<*>>().also { tool ->
                    every { tool.name } returns "FreeCaseStarterForUser"
                    coEvery { tool.executeWithJson(any(), any()) } answers {
                        val userId = objectMapper.readTree(firstArg<String>())["userId"].asText()
                        starterCalls += userId
                        starterContexts += secondArg<ToolContext>()
                        starterAnswers[userId] ?: startedCase()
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

            /** Runs the test run with [search] (and the start tool, unless [withStarter] is false). */
            suspend fun testRun(
                search: StandardTool<*>,
                withStarter: Boolean = true,
                request: LoopTestRunRequest = runRequest(),
            ): LoopTestRunResult {
                tools = if (withStarter) listOf(search, starterTool) else listOf(search)
                return service.run(request)
            }

            fun completed(result: LoopTestRunResult): LoopRunOutcome.Completed = result.outcome.shouldBeInstanceOf<LoopRunOutcome.Completed>()

            /** `n` end users `user-1`..`user-n`, all able to be served, and the page of items that returns them in order. */
            fun usersAndSearch(n: Int): StandardTool<*> {
                val ids = (1..n).map { "user-$it" }
                ids.forEach { knownUser(it) }
                return searchTool { page(*ids.map { "e-$it" to it }.toTypedArray()) }
            }
        }

        // -------------------------------------------------------------------------
        // The result: counts, real starts
        // -------------------------------------------------------------------------

        "starts real cases and counts them as the real run does: no matching user and no agent access are one count" {
            val f = Fixture()
            listOf("user-a", "user-c").forEach { f.knownUser(it) }
            f.knownUser("user-b", deployed = false)
            f.knownUser("user-d", readsNamespace = false)
            val search =
                f.searchTool {
                    f.page("e1" to "user-a", "e2" to "user-b", "e3" to "ghost", "e4" to null, "e5" to "user-c", "e6" to "user-d")
                }

            val outcome = f.completed(f.testRun(search))

            outcome.started shouldBe 2
            outcome.startedCaseIds shouldBe f.startedIds
            // two entities without a matching user (ghost, no target) + one user without the agent
            outcome.noAgentAccess shouldBe 3
            outcome.failed shouldBe 1
            outcome.returned shouldBe 6
            outcome.unknownOutcome shouldBe 0
            val summary = outcome.summary()
            summary shouldContain "Test run, limited to $defaultMaxCases started case(s)."
            summary shouldContain "Started 2 case(s) with 'Reporter' out of 6 entity/entities returned by 'SearchItems' over 1 page(s)"
            summary shouldContain "Refused, user cannot access 'Reporter': 3"
            summary shouldContain "Failed to start: 1"
            summary shouldContain "Started cases (first 10):"
            f.startedIds.forEach { summary shouldContain "- $it" }
            summary shouldNotContain "Would start"
            summary shouldNotContain "Test run stopped"
            summary shouldNotContain "http"
        }

        "calls the start tool for each entity that has an end user, refused ones included, one at a time and in order" {
            val f = Fixture()
            val a = f.knownUser("user-a")
            val b = f.knownUser("user-b", deployed = false)
            val d = f.knownUser("user-d", readsNamespace = false)
            val c = f.knownUser("user-c")
            val search = f.searchTool { f.page("e1" to "user-a", "e2" to "user-b", "e3" to "ghost", "e4" to "user-d", "e5" to "user-c") }

            f.testRun(search)

            // ghost has no end user: the tool is not called for it, as the real run does not enqueue it
            f.starterCalls shouldBe listOf(a, b, d, c).map { it.id.toString() }
            coVerify(exactly = 4) { f.starterTool.executeWithJson(any(), any()) }
        }

        // -------------------------------------------------------------------------
        // The limit of started cases
        // -------------------------------------------------------------------------

        "stops after exactly maxCases started cases and reports the entities it did not look at" {
            val f = Fixture()
            val search = f.usersAndSearch(6)

            val outcome = f.completed(f.testRun(search, request = runRequest(maxCases = 2)))

            outcome.started shouldBe 2
            f.starterCalls.size shouldBe 2
            outcome.caseLimit shouldBe 2
            outcome.notProcessedAfterCaseLimit shouldBe 4
            val summary = outcome.summary()
            summary shouldContain "Test run, limited to 2 started case(s)."
            summary shouldContain "Test run stopped after 2 started case(s); 4 entity/entities not processed."
        }

        "refused or failed entities do not count towards maxCases, and the tool is called for them" {
            val f = Fixture()
            val b = f.knownUser("user-b", deployed = false)
            val a = f.knownUser("user-a")
            val d = f.knownUser("user-d", readsNamespace = false)
            val c = f.knownUser("user-c")
            val e = f.knownUser("user-e")
            val search =
                f.searchTool { f.page("e1" to "user-b", "e2" to "user-a", "e3" to "user-d", "e4" to "user-c", "e5" to "user-e") }

            val outcome = f.completed(f.testRun(search, request = runRequest(maxCases = 2)))

            f.starterCalls shouldBe listOf(b, a, d, c).map { it.id.toString() }
            outcome.started shouldBe 2
            outcome.noAgentAccess shouldBe 1
            outcome.failed shouldBe 1
            outcome.notProcessedAfterCaseLimit shouldBe 1
            f.starterCalls shouldNotContain e.id.toString()
            outcome.summary() shouldContain "Test run stopped after 2 started case(s); 1 entity/entities not processed."
        }

        "maxCases is 5 when the request gives none" {
            val f = Fixture()
            val search = f.usersAndSearch(8)

            val outcome = f.completed(f.testRun(search, request = runRequest(maxCases = null)))

            defaultMaxCases shouldBe 5
            outcome.started shouldBe defaultMaxCases
            f.starterCalls.size shouldBe defaultMaxCases
            outcome.caseLimit shouldBe defaultMaxCases
            outcome.notProcessedAfterCaseLimit shouldBe 3
        }

        "maxCases can be as high as the limit, and no higher" {
            val f = Fixture()
            val search = f.usersAndSearch(12)

            f.completed(f.testRun(search, request = runRequest(maxCases = maxCasesLimit))).started shouldBe maxCasesLimit

            shouldThrow<UnprocessableEntityException> {
                f.testRun(search, request = runRequest(maxCases = maxCasesLimit + 1))
            }.message shouldContain "maxCases"
            shouldThrow<UnprocessableEntityException> { f.testRun(search, request = runRequest(maxCases = 0)) }
            // each refused request wrote no case: only the one of the accepted run exists
            f.created.size shouldBe 1
        }

        "does not say the limit stopped the run when every entity was looked at" {
            val f = Fixture()
            val search = f.usersAndSearch(2)

            val outcome = f.completed(f.testRun(search, request = runRequest(maxCases = 2)))

            outcome.started shouldBe 2
            outcome.notProcessedAfterCaseLimit shouldBe 0
            outcome.summary() shouldNotContain "Test run stopped"
        }

        // -------------------------------------------------------------------------
        // How the start tool is called
        // -------------------------------------------------------------------------

        "calls the start tool for real, as the loop user, with a context that names the parent case, and journals the call" {
            val f = Fixture()
            val user = f.knownUser("user-a")

            f.testRun(f.searchTool { f.page("e1" to "user-a") })

            coVerify(exactly = 1) { f.starterTool.executeWithJson(any(), any()) }
            val parentCase = f.created.single()
            val context = f.starterContexts.single()
            context.userId shouldBe loopUser.id
            context.userExternalId shouldBe loopUser.externalId
            context.namespaceId shouldBe namespaceId
            context.agentName shouldBe "LoopAgent"
            // the start tool reads its calling case from the events of the context
            context.caseId shouldBe parentCase.id
            // the call is journaled like the search call, and the id of the request travels to the tool
            val requests = f.stored.filterIsInstance<ToolRequestEvent>()
            requests.map { it.toolName } shouldBe listOf("SearchItems", "FreeCaseStarterForUser")
            val startRequest = requests.last()
            startRequest.args shouldContain user.id.toString()
            startRequest.args shouldContain "\"agentName\":\"Reporter\""
            context.toolRequestId shouldBe startRequest.toolRequestId
            val startResponse = f.stored.filterIsInstance<ToolResponseEvent>().last()
            startResponse.toolRequestId shouldBe startRequest.toolRequestId
            startResponse.success shouldBe true
            startResponse.structuredOutput.toString() shouldContain f.startedIds.single().toString()
        }

        // -------------------------------------------------------------------------
        // Limits: those of a real run, unchanged
        // -------------------------------------------------------------------------

        "acts on at most agentLoopMaxItems entities and reports the others as over the limit" {
            val f = Fixture(maxItems = 2)
            val search = f.usersAndSearch(3)

            val outcome = f.completed(f.testRun(search))

            outcome.started shouldBe 2
            outcome.overLimit shouldBe 1
            outcome.notProcessedAfterCaseLimit shouldBe 0
            outcome.summary() shouldContain "over the limit of 2"
            outcome.summary() shouldNotContain "Test run stopped"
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

            val outcome = f.completed(f.testRun(search))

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

            val result = f.testRun(f.searchTool { f.page("e1" to "user-a") })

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

            val requests = f.stored.filterIsInstance<ToolRequestEvent>()
            val responses = f.stored.filterIsInstance<ToolResponseEvent>()
            requests.map { it.toolName } shouldBe listOf("SearchItems", "FreeCaseStarterForUser")
            responses.map { it.toolRequestId } shouldBe requests.map { it.toolRequestId }
            responses.all { it.success } shouldBe true

            val summary = messages.last()
            summary.actor.role shouldBe ActorRole.AGENT
            val summaryText = (summary.content.single() as MessageContent.Text).content
            summaryText shouldContain "Started 1 case(s)"
            summaryText shouldContain f.startedIds.single().toString()
            f.stored.last().shouldBeInstanceOf<AgentFinishedEvent>()
            // read back ordered by timestamp: strictly increasing
            f.stored.map { it.timestamp }.zipWithNext().all { (a, b) -> a < b } shouldBe true
            f.stored.all { it.caseId == case.id && it.namespaceId == namespaceId } shouldBe true
        }

        "the title falls back to the prompt content when no name is given" {
            val f = Fixture()

            f.testRun(f.searchTool { f.page() }, request = runRequest(name = null))

            f.created.single().title shouldContain promptContent
        }

        "a failing search is written in the case as a warning, with a case that still finishes" {
            val f = Fixture()

            val result = f.testRun(f.searchTool { ToolExecutionResult(output = "backend down", success = false) })

            result.outcome.shouldBeInstanceOf<LoopRunOutcome.Aborted>().reason shouldContain "backend down"
            f.stored.filterIsInstance<WarnEvent>().single().message shouldContain "returned a failure"
            f.stored.last().shouldBeInstanceOf<AgentFinishedEvent>()
            f.updated.single().status shouldBe CaseStatus.IDLE
            f.starterCalls.shouldBeEmpty()
        }

        "a loop agent without the start tool is reported as a run that cannot proceed, before searching" {
            val f = Fixture()
            var searched = false
            val search = f.searchTool { searched = true; f.page() }

            val result = f.testRun(search, withStarter = false)

            result.outcome.shouldBeInstanceOf<LoopRunOutcome.Aborted>().reason shouldContain "'FreeCaseStarterForUser' tool is not available"
            searched shouldBe false
        }

        "a loop agent that cannot be resolved for its user is reported in the case, as tool access problems are" {
            val f = Fixture()
            f.resolveFailure = IllegalStateException("integration not granted")

            val result = f.testRun(f.searchTool { f.page() })

            result.outcome.shouldBeInstanceOf<LoopRunOutcome.Aborted>().reason shouldContain "integration not granted"
            f.stored.filterIsInstance<WarnEvent>().single().message shouldContain "could not be resolved"
        }

        // -------------------------------------------------------------------------
        // Refused before any case exists
        // -------------------------------------------------------------------------

        "refuses a loop agent deployed to no user" {
            val f = Fixture(deployedUserIds = emptySet())

            shouldThrow<UnprocessableEntityException> { f.testRun(f.searchTool { f.page() }) }.message shouldContain "deployed to no user"
            f.created.shouldBeEmpty()
        }

        "refuses a loop agent deployed to several users, as the scheduler does" {
            val f = Fixture(deployedUserIds = setOf(loopUser.id, UUID.randomUUID()))

            shouldThrow<UnprocessableEntityException> { f.testRun(f.searchTool { f.page() }) }.message shouldBe
                "The loop agent reaches 2 users, so the loop would run 2 times. Deploy the loop agent to a single user."
            f.created.shouldBeEmpty()
            f.starterCalls.shouldBeEmpty()
        }

        "refuses an agent that is not a loop agent" {
            val f = Fixture(mode = ExecutionMode.SIMPLE)

            shouldThrow<UnprocessableEntityException> { f.testRun(f.searchTool { f.page() }) }.message shouldContain "not LOOP"
            f.created.shouldBeEmpty()
        }

        "refuses an unknown agent" {
            val f = Fixture(agentExists = false)

            shouldThrow<ResourceNotFoundException> { f.testRun(f.searchTool { f.page() }) }
            f.created.shouldBeEmpty()
        }

        "refuses a flow configuration that is not a valid loop payload" {
            val f = Fixture()
            val search = f.searchTool { f.page() }

            shouldThrow<UnprocessableEntityException> { f.testRun(search, request = runRequest(flow = objectMapper.readTree("[1]"))) }
                .message shouldContain "JSON object"
            shouldThrow<UnprocessableEntityException> {
                f.testRun(search, request = runRequest(flow = objectMapper.readTree("""{"search": {"tool": " "}, "act": {"agentName": "Reporter"}}""")))
            }.message shouldContain "blank 'search.tool'"
            f.created.shouldBeEmpty()
        }

        // -------------------------------------------------------------------------
        // Failures: real cases may already exist
        // -------------------------------------------------------------------------

        "deletes the case when writing it fails before any case was started" {
            val f = Fixture()
            every { f.caseEventService.create(any()) } throws IllegalStateException("store down")

            shouldThrow<IllegalStateException> { f.testRun(f.searchTool { f.page() }) }

            f.deleted shouldBe listOf(f.created.single().id)
        }

        "keeps the parent case when something fails after a case was started, and says what happened" {
            val f = Fixture()
            f.knownUser("user-a")
            f.knownUser("user-b")
            // the first write of the events fails, once all the starts are done
            f.failNextEventWrites = 1

            val result = f.testRun(f.searchTool { f.page("e1" to "user-a", "e2" to "user-b") })

            f.deleted.shouldBeEmpty()
            f.startedIds.size shouldBe 2
            val reason = result.outcome.shouldBeInstanceOf<LoopRunOutcome.Aborted>().reason
            reason shouldContain "store down"
            f.startedIds.forEach { reason shouldContain it.toString() }
            result.caseId shouldBe f.created.single().id
            // what happened so far is in the case: the calls, then a warning with the reason
            f.stored.filterIsInstance<ToolRequestEvent>().map { it.toolName } shouldBe
                listOf("SearchItems", "FreeCaseStarterForUser", "FreeCaseStarterForUser")
            f.stored.filterIsInstance<WarnEvent>().single().message shouldContain "store down"
            f.stored.last().shouldBeInstanceOf<AgentFinishedEvent>()
            f.updated.single().status shouldBe CaseStatus.IDLE
        }

        "keeps the parent case when writing fails for good after a case was started" {
            val f = Fixture()
            f.knownUser("user-a")
            f.failNextEventWrites = Int.MAX_VALUE

            val result = f.testRun(f.searchTool { f.page("e1" to "user-a") })

            f.deleted.shouldBeEmpty()
            result.outcome.shouldBeInstanceOf<LoopRunOutcome.Aborted>().reason shouldContain f.startedIds.single().toString()
        }

        // -------------------------------------------------------------------------
        // Parity with the real run
        // -------------------------------------------------------------------------

        /** Runs the real loop on [search] and [f]'s start tool stand-in, with the tools called straight, as a queue would. */
        suspend fun realRun(
            f: Fixture,
            search: StandardTool<*>,
        ): LoopRunOutcome.Completed {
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
            return runner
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
        }

        fun Fixture.parityWorld(): StandardTool<*> {
            listOf("user-a", "user-c").forEach { knownUser(it) }
            knownUser("user-b", deployed = false)
            knownUser("user-d", readsNamespace = false)
            return searchTool {
                page("e1" to "user-a", "e2" to "user-b", "e3" to "ghost", "e4" to null, "e5" to "user-c", "e6" to "user-d")
            }
        }

        "parity: with a maxCases above the eligible entities, the test run counts what the real run counts" {
            val f = Fixture()
            val search = f.parityWorld()

            val real = realRun(f, search)
            val tested = f.completed(f.testRun(search, request = runRequest(maxCases = maxCasesLimit)))

            tested.started shouldBe real.started
            tested.noAgentAccess shouldBe real.noAgentAccess
            tested.failed shouldBe real.failed
            tested.unknownOutcome shouldBe real.unknownOutcome
            tested.returned shouldBe real.returned
            tested.overLimit shouldBe real.overLimit
            real.started shouldBe 2
            real.noAgentAccess shouldBe 3
            real.failed shouldBe 1
            tested.notProcessedAfterCaseLimit shouldBe 0
            // the summary of the real run is the one of the test run, but for the header line
            tested.summary().lines().drop(1) shouldBe tested.copy(caseLimit = null).summary().lines()
        }

        "parity: with a smaller maxCases, the test run starts exactly that many cases" {
            val f = Fixture()
            val search = f.parityWorld()

            val real = realRun(f, search)
            val tested = f.completed(f.testRun(search, request = runRequest(maxCases = 1)))

            real.started shouldBe 2
            tested.started shouldBe 1
            tested.notProcessedAfterCaseLimit shouldBe 5
        }

        "the summary of a real run is unchanged when no case limit is set" {
            val f = Fixture()
            val search = f.parityWorld()

            val summary = realRun(f, search).summary()

            summary shouldNotContain "Test run"
            summary shouldContain "Started 2 case(s) with 'Reporter' out of 6 entity/entities returned by 'SearchItems' over 1 page(s) (totalCount=6)."
        }
    })
