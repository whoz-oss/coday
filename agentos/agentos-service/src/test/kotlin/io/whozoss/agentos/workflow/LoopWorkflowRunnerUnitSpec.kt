package io.whozoss.agentos.workflow

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.casePlugin.CaseStarterOutput
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.coRunCatching
import kotlinx.coroutines.CancellationException
import java.util.UUID

/**
 * Unit tests for [LoopWorkflowRunnerService]: guards, SEARCH phase error handling and ACT phase
 * per-entity outcomes. Cases are started through the `FreeCaseStarter` tool, observed here through a recording
 * stand-in that answers like the real one.
 *
 * Convention used in search tool JSON:
 * - `entityId` (root) = business entity id, e.g. `"task-alice"` — injected into the context.
 * - `targets[0].entityId` = AgentOS user external id, e.g. `"alice"` — used for user resolution.
 */
class LoopWorkflowRunnerUnitSpec :
    StringSpec({

        val objectMapper = ObjectMapper().registerKotlinModule()
        val namespaceId: UUID = UUID.randomUUID()
        val caseId: UUID = UUID.randomUUID()
        val prompt =
            "This talent has not completed their profile. As their manager, I need you to help me review and improve it."

        val triggerUser =
            User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "ext-trigger", email = "t@example.com")

        val payload =
            objectMapper.readValue(
                """
                {
                    "search": {
                        "tool": "SearchTalents",
                        "params": {"talentId": ["6ac76692a909eaaae0b078d6"], "resolveTargets": ["MANAGER"], "next": null}
                    },
                    "act": {"agentName": "ProfileCaretaker", "promptTemplate": "$prompt"}
                }
                """.trimIndent(),
                AgentLoopPayload::class.java,
            )

        /** One call received by the stand-in `FreeCaseStarter` tool. */
        data class Call(
            val input: JsonNode,
            val toolContext: ToolContext,
        ) {
            val agentName: String get() = input["agentName"].asText()
            val prompt: String get() = input["prompt"].asText()
            val userId: UUID? get() = input["userId"]?.asText()?.let(UUID::fromString)
            val context: JsonNode get() = input["sessionContext"]
        }

        // -------------------------------------------------------------------------
        // Fixture — fresh mocks per test
        // -------------------------------------------------------------------------

        class Fixture(
            objectMapper: ObjectMapper,
            maxItems: Int = 50,
            maxPages: Int = 20,
            pageSize: Int? = null,
        ) {
            val userService = mockk<UserService>()
            val toolQueue = mockk<LoopToolQueue>()
            val calls = mutableListOf<Call>()
            val startedIds = mutableListOf<UUID>()

            /** What the stand-in answers; set a refusal or a throw to test the loop's reading of it. */
            var answer: (Call) -> ToolExecutionResult = { success(UUID.randomUUID().also { startedIds += it }) }

            /** Stands in for the `FreeCaseStarter` tool: records the call, answers like the real one. */
            val starterTool: StandardTool<*> =
                mockk<StandardTool<*>>().also { tool ->
                    every { tool.name } returns "FreeCaseStarterForUser"
                    coEvery { tool.executeWithJson(any(), any()) } answers {
                        val call = Call(objectMapper.readTree(firstArg<String>()), secondArg())
                        calls += call
                        answer(call)
                    }
                }

            val runner =
                LoopWorkflowRunnerService(
                    objectMapper = objectMapper,
                    userService = userService,
                    limitsConfig =
                        LimitsConfigProperties(agentLoopMaxItems = maxItems, agentLoopMaxPages = maxPages),
                    toolQueue = toolQueue,
                )

            init {
                coEvery { toolQueue.execute(any(), any(), any()) } coAnswers {
                    val requests = firstArg<List<ToolRequestEvent>>()
                    val run = secondArg<LoopRunContext>()
                    val user = checkNotNull(run.triggerUser)
                    requests.associate { request ->
                        val tool = run.tools.single { it.name == request.toolName }
                        // coRunCatching: a cancellation propagates, as it does out of the real queue.
                        val result =
                            coRunCatching {
                                tool.executeWithJson(
                                    request.args,
                                    ToolContext(run.namespaceId, user.id, user.externalId, caseEvents, run.agentName),
                                )
                            }.getOrElse { ToolExecutionResult.error(it.message.orEmpty()) }
                        request.toolRequestId to result
                    }
                }
            }

            var caseEvents: List<CaseEvent> = emptyList()

            fun success(id: UUID): ToolExecutionResult =
                ToolExecutionResult.success(
                    "Case $id started.",
                    metadata = mapOf("caseId" to id.toString(), "agentName" to "ProfileCaretaker"),
                    structuredOutput = objectMapper.valueToTree(CaseStarterOutput(caseId = id)),
                )

            fun knownUser(externalId: String): User =
                User(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    externalId = externalId,
                    email = "$externalId@example.com",
                ).also { every { userService.findByExternalId(externalId) } returns it }
        }

        /**
         * Builds a mock search tool whose structured output contains items with:
         * - `entityId` = `"task-$userExternalId"` (business entity id)
         * - `targets[0].entityType` = `"User"`, `targets[0].entityId` = `userExternalId` (AgentOS user external id)
         *
         * This validates that the runner correctly reads the user id from the target with entityType='User'.
         */
        fun searchTool(
            userExternalIds: List<String>,
            next: String? = null,
            success: Boolean = true,
            structured: Boolean = true,
        ): StandardTool<*> {
            val data =
                userExternalIds.joinToString(",") { userExtId ->
                    """
                    {
                        "entityType": "TALENT",
                        "entityId": "task-$userExtId",
                        "targets": [{"entityType": "User", "entityId": "$userExtId"}]
                    }
                    """.trimIndent()
                }
            val node =
                objectMapper.readTree(
                    """{"data": [$data], "metadata": {"totalCount": ${userExternalIds.size}, "next": ${
                        next?.let {
                            "\"$it\""
                        } ?: "null"
                    }}}""",
                )
            return mockk<StandardTool<*>>().also { tool ->
                every { tool.name } returns "SearchTalents"
                coEvery { tool.executeWithJson(any(), any()) } returns
                    ToolExecutionResult(
                        output = "search output",
                        success = success,
                        structuredOutput = node.takeIf { structured },
                    )
            }
        }

        /** A search page answer: one item per user external id, targeting that user, plus the cursor of the next page. */
        fun pageResult(
            userExternalIds: List<String>,
            next: String?,
        ): ToolExecutionResult =
            ToolExecutionResult(
                output = "page",
                success = true,
                structuredOutput =
                    objectMapper.valueToTree(
                        mapOf(
                            "data" to
                                userExternalIds.map {
                                    mapOf(
                                        "entityType" to "TALENT",
                                        "entityId" to "task-$it",
                                        "targets" to listOf(mapOf("entityType" to "User", "entityId" to it)),
                                    )
                                },
                            "metadata" to mapOf("totalCount" to 100, "next" to next),
                        ),
                    ),
            )

        /**
         * A search tool answering each call with [respond], given the cursor it received as `next` (null on the first
         * page). Every JSON input received is appended to [received].
         */
        fun pagedSearchTool(
            received: MutableList<JsonNode>,
            respond: (cursor: String?) -> ToolExecutionResult,
        ): StandardTool<*> =
            mockk<StandardTool<*>>().also { tool ->
                every { tool.name } returns "SearchTalents"
                coEvery { tool.executeWithJson(any(), any()) } answers {
                    val json = objectMapper.readTree(firstArg<String>())
                    received.add(json)
                    respond(json.get("next")?.takeIf { !it.isNull }?.asText())
                }
            }

        fun context(
            tools: Collection<StandardTool<*>>,
            user: User? = triggerUser,
        ) = LoopRunContext(
            namespaceId = namespaceId,
            caseId = caseId,
            agentName = "loop-agent",
            triggerUser = user,
            tools = tools,
            agentId = UUID.randomUUID(),
            runId = UUID.randomUUID(),
            publishEvent = {},
        )

        /** Runs with the search tool and the `FreeCaseStarter` stand-in both available, as a configured loop is. */
        suspend fun Fixture.run(
            search: StandardTool<*>,
            shouldContinue: () -> Boolean = { true },
        ): LoopRunOutcome = runner.run(payload, context(listOf(search, starterTool)), shouldContinue)

        fun LoopRunOutcome.reason(): String = shouldBeInstanceOf<LoopRunOutcome.Aborted>().reason

        // -------------------------------------------------------------------------
        // Guards
        // -------------------------------------------------------------------------

        "aborts without a triggering user" {
            val f = Fixture(objectMapper)

            f.runner
                .run(payload, context(listOf(searchTool(listOf("a")), f.starterTool), user = null)) { true }
                .reason() shouldContain "identified user"
        }

        "aborts when FreeCaseStarter is not among the agent tools, before searching" {
            val f = Fixture(objectMapper)
            val search = searchTool(listOf("a"))

            val reason = f.runner.run(payload, context(listOf(search))) { true }.reason()

            reason shouldContain "'FreeCaseStarterForUser' tool is not available"
            reason shouldContain "CASE integration"
            coVerify(exactly = 0) { search.executeWithJson(any(), any()) }
        }

        "finds FreeCaseStarter under its integration prefix" {
            val f = Fixture(objectMapper)
            val prefixed =
                mockk<StandardTool<*>>().also { tool ->
                    every { tool.name } returns "STARTER__FreeCaseStarterForUser"
                    coEvery { tool.executeWithJson(any(), any()) } returns f.success(UUID.randomUUID())
                }
            // the end user is the triggering user, so no ADMIN right is involved
            every { f.userService.findByExternalId("alice") } returns triggerUser

            val outcome =
                f.runner
                    .run(payload, context(listOf(searchTool(listOf("alice")), prefixed))) { true }
                    .shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.started shouldBe 1
        }

        "aborts, without executing any tool, when FreeCaseStarterForUser is ambiguous" {
            val f = Fixture(objectMapper)
            val search = searchTool(listOf("a"))

            fun starter(name: String) = mockk<StandardTool<*>>().also { every { it.name } returns name }
            val first = starter("CASE_A__FreeCaseStarterForUser")
            val second = starter("CASE_B__FreeCaseStarterForUser")

            val reason = f.runner.run(payload, context(listOf(search, first, second))) { true }.reason()

            reason shouldContain "ambiguous"
            reason shouldContain "CASE_A__FreeCaseStarterForUser"
            reason shouldContain "CASE_B__FreeCaseStarterForUser"
            coVerify(exactly = 0) { search.executeWithJson(any(), any()) }
            coVerify(exactly = 0) { first.executeWithJson(any(), any()) }
            coVerify(exactly = 0) { second.executeWithJson(any(), any()) }
        }

        // -------------------------------------------------------------------------
        // SEARCH phase failures
        // -------------------------------------------------------------------------

        "aborts when the search tool is not among the agent tools" {
            val f = Fixture(objectMapper)

            f.runner.run(payload, context(listOf(f.starterTool))) { true }.reason() shouldContain
                "Search tool 'SearchTalents' is not available"
        }

        "finds the search tool under its integration prefix" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            val prefixed =
                mockk<StandardTool<*>>().also { tool ->
                    every { tool.name } returns "USER_GROUP__SearchTalents"
                    coEvery { tool.executeWithJson(any(), any()) } returns
                        ToolExecutionResult(
                            output = "ok",
                            success = true,
                            structuredOutput =
                                objectMapper.readTree(
                                    """{"data": [{"entityType": "TALENT", "entityId": "t", "targets": [{"entityType": "User", "entityId": "alice"}]}], "metadata": {"totalCount": 1, "next": null}}""",
                                ),
                        )
                }

            val outcome =
                f.runner
                    .run(payload, context(listOf(prefixed, f.starterTool))) { true }
                    .shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.started shouldBe 1
        }

        "aborts, without executing any tool, when the search tool is ambiguous" {
            val f = Fixture(objectMapper)

            fun prefixed(name: String) = mockk<StandardTool<*>>().also { every { it.name } returns name }
            val first = prefixed("USER_GROUP_A__SearchTalents")
            val second = prefixed("USER_GROUP_B__SearchTalents")

            val reason = f.runner.run(payload, context(listOf(first, second, f.starterTool))) { true }.reason()

            reason shouldContain "ambiguous"
            reason shouldContain "USER_GROUP_A__SearchTalents"
            reason shouldContain "USER_GROUP_B__SearchTalents"
            coVerify(exactly = 0) { first.executeWithJson(any(), any()) }
            coVerify(exactly = 0) { second.executeWithJson(any(), any()) }
            f.calls shouldBe emptyList()
        }

        "aborts when the search tool throws" {
            val tool = mockk<StandardTool<*>>()
            every { tool.name } returns "SearchTalents"
            coEvery { tool.executeWithJson(any(), any()) } throws IllegalStateException("backend down")

            Fixture(objectMapper).run(tool).reason() shouldContain "backend down"
        }

        "aborts when the search tool reports a failure" {
            Fixture(objectMapper)
                .run(searchTool(listOf("a"), success = false))
                .reason() shouldContain "returned a failure"
        }

        "aborts when the search tool returns no structured output" {
            Fixture(objectMapper)
                .run(searchTool(listOf("a"), structured = false))
                .reason() shouldContain "no structured output"
        }

        "aborts when the structured output does not match SearchResult" {
            val tool = mockk<StandardTool<*>>()
            every { tool.name } returns "SearchTalents"
            coEvery { tool.executeWithJson(any(), any()) } returns
                ToolExecutionResult(
                    output = "x",
                    success = true,
                    structuredOutput = objectMapper.readTree("""{"items": 3}"""),
                )

            Fixture(objectMapper).run(tool).reason() shouldContain "expected format"
        }

        "search tool receives the searchInput and the triggering user identity" {
            val f = Fixture(objectMapper)
            val tool = searchTool(emptyList())
            val json = slot<String>()
            val toolContext = slot<ToolContext>()

            f.run(tool)

            coVerify { tool.executeWithJson(capture(json), capture(toolContext)) }
            objectMapper.readTree(json.captured) shouldBe payload.search.params
            toolContext.captured.userId shouldBe triggerUser.metadata.id
            toolContext.captured.userExternalId shouldBe "ext-trigger"
            toolContext.captured.namespaceId shouldBe namespaceId
        }

        // -------------------------------------------------------------------------
        // ACT phase
        // -------------------------------------------------------------------------

        "starts one case per entity through FreeCaseStarter, for the end user, and reports its id" {
            val f = Fixture(objectMapper)
            val alice = f.knownUser("alice")

            val outcome = f.run(searchTool(listOf("alice"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.startedCaseIds shouldBe f.startedIds
            outcome.summary() shouldContain f.startedIds.single().toString()
            f.calls.single().also { call ->
                call.agentName shouldBe "ProfileCaretaker"
                call.prompt shouldBe prompt
                call.userId shouldBe alice.metadata.id
                // the entity travels as the context of the new case, not in the prompt
                val activeContext = call.context["activeContext"].single()
                activeContext["type"].asText() shouldBe "TALENT"
                activeContext["data"]["id"].asText() shouldBe "task-alice"
            }
        }

        "submits independent ACT calls as one batch with stable IDs for the same turn" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            f.knownUser("bob")
            val runContext = context(listOf(searchTool(listOf("alice", "bob")), f.starterTool))
            val batches = mutableListOf<List<ToolRequestEvent>>()

            repeat(2) { f.runner.run(payload, runContext) { true } }
            coVerify(exactly = 4) { f.toolQueue.execute(capture(batches), runContext, any()) }

            batches.map { it.size } shouldBe listOf(1, 2, 1, 2)
            val ids = batches.take(2).flatten().map { it.id }
            ids.toSet().size shouldBe 3
            batches.drop(2).flatten().map { it.id } shouldBe ids
        }

        "FreeCaseStarter is called as the triggering user, in the loop's namespace and with the loop's case events" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            val loopEvents = listOf<CaseEvent>(WarnEvent(namespaceId = namespaceId, caseId = caseId, message = "x"))
            f.caseEvents = loopEvents

            f.runner.run(payload, context(listOf(searchTool(listOf("alice")), f.starterTool))) { true }

            f.calls.single().toolContext.also {
                it.userId shouldBe triggerUser.metadata.id
                it.userExternalId shouldBe "ext-trigger"
                it.namespaceId shouldBe namespaceId
                // the tool reads the loop's case from these events and records it as the origin of the new one
                it.caseEvents shouldBe loopEvents
            }
        }

        "when the end user is the triggering user, they are sent as userId too: the service treats them as the caller" {
            val f = Fixture(objectMapper)
            every { f.userService.findByExternalId("ext-trigger") } returns triggerUser

            f.run(searchTool(listOf("ext-trigger")))

            f.calls
                .single()
                .input["userId"]
                .asText() shouldBe triggerUser.metadata.id.toString()
        }

        "rows without entityType and with unknown fields are still processed" {
            val f = Fixture(objectMapper)
            val alice = f.knownUser("alice")
            // The spec's plain ObjectMapper fails on unknown properties by default: this also checks
            // that SearchResult types ignore them explicitly, independently of the mapper configuration.
            val node =
                objectMapper.readTree(
                    """
                    {"data": [{"entityId": "task-alice", "name": "Task A", "targets": [{"entityType": "User", "entityId": "alice", "role": "OWNER"}]}],
                     "metadata": {"totalCount": 1, "next": null, "page": 1}, "extra": true}
                    """.trimIndent(),
                )
            val tool =
                mockk<StandardTool<*>>().also {
                    every { it.name } returns "SearchTalents"
                    coEvery { it.executeWithJson(any(), any()) } returns
                        ToolExecutionResult(output = "ok", success = true, structuredOutput = node)
                }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.started shouldBe 1
            f.calls.single().userId shouldBe alice.metadata.id
            f.calls.single().prompt shouldBe prompt
        }

        "skips entities whose targets list is null" {
            val f = Fixture(objectMapper)
            val node =
                objectMapper.readTree(
                    """{"data": [{"entityType": "TALENT", "entityId": "task-ghost"}], "metadata": {"totalCount": 1, "next": null}}""",
                )
            val tool =
                mockk<StandardTool<*>>().also {
                    every { it.name } returns "SearchTalents"
                    coEvery { it.executeWithJson(any(), any()) } returns
                        ToolExecutionResult(output = "ok", success = true, structuredOutput = node)
                }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.noAgentAccess shouldBe 1
            outcome.started shouldBe 0
            f.calls shouldBe emptyList()
        }

        "skips entities whose targets list is empty" {
            val f = Fixture(objectMapper)
            val node =
                objectMapper.readTree(
                    """{"data": [{"entityType": "TALENT", "entityId": "task-ghost", "targets": []}], "metadata": {"totalCount": 1, "next": null}}""",
                )
            val tool =
                mockk<StandardTool<*>>().also {
                    every { it.name } returns "SearchTalents"
                    coEvery { it.executeWithJson(any(), any()) } returns
                        ToolExecutionResult(output = "ok", success = true, structuredOutput = node)
                }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.noAgentAccess shouldBe 1
            outcome.started shouldBe 0
            f.calls shouldBe emptyList()
        }

        "skips entities without a matching AgentOS user (target present but unknown)" {
            val f = Fixture(objectMapper)
            // targets[0].entityId = "ghost" but no user registered with that external id
            every { f.userService.findByExternalId("ghost") } returns null

            val outcome = f.run(searchTool(listOf("ghost"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.noAgentAccess shouldBe 1
            outcome.started shouldBe 0
            f.calls shouldBe emptyList()
        }

        "an unknown user and a refused agent access add up in the single Refused line" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            every { f.userService.findByExternalId("ghost") } returns null
            f.answer = { ToolExecutionResult.error("not deployed", errorType = "AGENT_NOT_AVAILABLE") }

            val outcome = f.run(searchTool(listOf("alice", "ghost"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.noAgentAccess shouldBe 2
            outcome.summary() shouldContain "- Refused, user cannot access '${outcome.targetAgent}': 2"
            outcome.summary() shouldNotContain "no matching user"
        }

        // -------------------------------------------------------------------------
        // Reading what FreeCaseStarter answers
        // -------------------------------------------------------------------------

        "a FreeCaseStarter refusal because the agent is not available counts as no agent access" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            f.answer = { ToolExecutionResult.error("not deployed", errorType = "AGENT_NOT_AVAILABLE") }

            val outcome = f.run(searchTool(listOf("alice"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.noAgentAccess shouldBe 1
            outcome.failed shouldBe 0
        }

        "any other FreeCaseStarter refusal counts as failed, and does not stop the loop" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            f.knownUser("bob")
            var first = true
            f.answer = {
                if (first) {
                    first = false
                    ToolExecutionResult.error(
                        "Only an administrator of the namespace can start a case for another user.",
                        errorType = "FORBIDDEN",
                    )
                } else {
                    f.success(UUID.randomUUID().also { f.startedIds += it })
                }
            }

            val outcome = f.run(searchTool(listOf("alice", "bob"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.failed shouldBe 1
            outcome.started shouldBe 1
            f.calls.size shouldBe 2
        }

        "a FreeCaseStarter that throws (say, its user's context is unavailable) counts as failed, and the loop goes on" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            f.knownUser("bob")
            var first = true
            f.answer = {
                if (first) {
                    first = false
                    error("boom")
                } else {
                    f.success(UUID.randomUUID().also { f.startedIds += it })
                }
            }

            val outcome = f.run(searchTool(listOf("alice", "bob"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.failed shouldBe 1
            outcome.noAgentAccess shouldBe 0
            outcome.started shouldBe 1
            f.calls.size shouldBe 2
        }

        "a success without a readable case id is counted as failed, not as started" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            f.answer = { ToolExecutionResult.success("started, apparently") }

            val outcome = f.run(searchTool(listOf("alice"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.failed shouldBe 1
            outcome.started shouldBe 0
        }

        "the case id is read from the structured output only: one found in the metadata alone counts as failed" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            f.answer = { ToolExecutionResult.success("ok", metadata = mapOf("caseId" to UUID.randomUUID().toString())) }

            val outcome = f.run(searchTool(listOf("alice"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.startedCaseIds shouldBe emptyList()
            outcome.failed shouldBe 1
        }

        // -------------------------------------------------------------------------
        // Limits
        // -------------------------------------------------------------------------

        "processes at most agentLoopMaxItems entities" {
            val f = Fixture(objectMapper, maxItems = 2)
            listOf("a", "b", "c").forEach { f.knownUser(it) }

            val outcome = f.run(searchTool(listOf("a", "b", "c"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.started shouldBe 2
            outcome.overLimit shouldBe 1
            outcome.summary() shouldContain "over the limit of 2"
            verify(exactly = 0) { f.userService.findByExternalId("c") }
        }

        "reports that more pages exist when the page limit stops the search" {
            val f = Fixture(objectMapper, maxPages = 1)

            val outcome =
                f.run(searchTool(emptyList(), next = "cursor-2")).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.hasMorePages shouldBe true
            outcome.searchStop shouldBe SearchStop.MAX_PAGES
            outcome.pages shouldBe 1
            outcome.summary() shouldContain "limit of 1 page(s) per run"
        }

        // -------------------------------------------------------------------------
        // Pagination of the SEARCH phase
        // -------------------------------------------------------------------------

        "collects every page, then acts on all the items" {
            val f = Fixture(objectMapper)
            listOf("a", "b", "c", "d").forEach { f.knownUser(it) }
            val received = mutableListOf<JsonNode>()
            val tool =
                pagedSearchTool(received) {
                    when (it) {
                        null -> pageResult(listOf("a", "b"), next = "c1")
                        "c1" -> pageResult(listOf("c"), next = "c2")
                        else -> pageResult(listOf("d"), next = null)
                    }
                }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            received.size shouldBe 3
            outcome.pages shouldBe 3
            outcome.returned shouldBe 4
            outcome.started shouldBe 4
            outcome.hasMorePages shouldBe false
            outcome.searchStop shouldBe SearchStop.EXHAUSTED
            outcome.totalCount shouldBe 100L
            f.calls.map { it.context["activeContext"].single()["data"]["id"].asText() } shouldBe
                listOf("task-a", "task-b", "task-c", "task-d")
            outcome.summary() shouldContain "over 3 page(s)"
        }

        "sends the previous cursor back as next, the other params being preserved" {
            val f = Fixture(objectMapper)
            listOf("a", "b").forEach { f.knownUser(it) }
            val received = mutableListOf<JsonNode>()
            val tool =
                pagedSearchTool(received) {
                    if (it == null) pageResult(listOf("a"), next = "c1") else pageResult(listOf("b"), next = null)
                }

            f.run(tool)

            val params = payload.search.params!!
            // first page: the params of the payload, as they are
            received[0] shouldBe params
            received[1][SearchResult.NEXT_PARAM].asText() shouldBe "c1"
            received[1]["talentId"] shouldBe params["talentId"]
            received[1]["resolveTargets"] shouldBe params["resolveTargets"]
            // the payload itself is not modified
            params[SearchResult.NEXT_PARAM].isNull shouldBe true
        }

        "stops fetching once agentLoopMaxItems are collected, and trims to it" {
            val f = Fixture(objectMapper, maxItems = 3)
            listOf("a", "b", "c").forEach { f.knownUser(it) }
            val received = mutableListOf<JsonNode>()
            val tool =
                pagedSearchTool(received) {
                    when (it) {
                        null -> pageResult(listOf("a", "b"), next = "c1")
                        "c1" -> pageResult(listOf("c", "d"), next = "c2")
                        else -> error("page 3 must not be fetched")
                    }
                }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            received.size shouldBe 2
            outcome.pages shouldBe 2
            outcome.returned shouldBe 4
            outcome.started shouldBe 3
            outcome.overLimit shouldBe 1
            outcome.searchStop shouldBe SearchStop.MAX_ITEMS
            outcome.summary() shouldContain "limit of 3 entities per run"
            verify(exactly = 0) { f.userService.findByExternalId("d") }
        }

        "stops fetching at agentLoopMaxPages and reports that more pages exist" {
            val f = Fixture(objectMapper, maxPages = 2)
            listOf("u1", "u2").forEach { f.knownUser(it) }
            val received = mutableListOf<JsonNode>()
            var n = 0
            val tool =
                pagedSearchTool(received) {
                    n++
                    pageResult(listOf("u$n"), next = "c$n")
                }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            received.size shouldBe 2
            outcome.pages shouldBe 2
            outcome.started shouldBe 2
            outcome.searchStop shouldBe SearchStop.MAX_PAGES
            outcome.summary() shouldContain "limit of 2 page(s) per run"
        }

        "stops fetching when a cursor repeats" {
            val f = Fixture(objectMapper)
            listOf("a", "b").forEach { f.knownUser(it) }
            val received = mutableListOf<JsonNode>()
            var n = 0
            val tool =
                pagedSearchTool(received) {
                    n++
                    pageResult(listOf(if (n == 1) "a" else "b"), next = "same")
                }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            // page 1 gave "same", page 2 gave it again: no page 3
            received.size shouldBe 2
            outcome.pages shouldBe 2
            outcome.started shouldBe 2
            outcome.searchStop shouldBe SearchStop.REPEATED_CURSOR
            outcome.summary() shouldContain "same pagination cursor twice"
        }

        "an entity returned by two pages starts a single case" {
            val f = Fixture(objectMapper)
            listOf("a", "b", "c").forEach { f.knownUser(it) }
            val received = mutableListOf<JsonNode>()
            val tool =
                pagedSearchTool(received) {
                    // the dataset shifted between the two calls: "b" is on both pages
                    if (it == null) {
                        pageResult(listOf("a", "b"), next = "c1")
                    } else {
                        pageResult(
                            listOf("b", "c"),
                            next = null,
                        )
                    }
                }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.returned shouldBe 3
            outcome.duplicates shouldBe 1
            outcome.started shouldBe 3
            f.calls.map { it.context["activeContext"].single()["data"]["id"].asText() } shouldBe
                listOf("task-a", "task-b", "task-c")
            outcome.summary() shouldContain "returned more than once by the search: 1"
        }

        "a tool ignoring the cursor returns page 1 again: nothing is started twice" {
            val f = Fixture(objectMapper)
            listOf("a", "b").forEach { f.knownUser(it) }
            val received = mutableListOf<JsonNode>()
            val tool = pagedSearchTool(received) { pageResult(listOf("a", "b"), next = "c1") }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            received.size shouldBe 2
            outcome.searchStop shouldBe SearchStop.REPEATED_CURSOR
            outcome.duplicates shouldBe 2
            outcome.started shouldBe 2
            f.calls.size shouldBe 2
        }

        "a cursor set in the payload params counts as followed" {
            val f = Fixture(objectMapper)
            f.knownUser("a")
            val received = mutableListOf<JsonNode>()
            val tool = pagedSearchTool(received) { pageResult(listOf("a"), next = "start") }
            val withCursor =
                AgentLoopPayload(
                    search =
                        AgentLoopSearch(
                            tool = "SearchTalents",
                            params = objectMapper.readTree("""{"next": "start"}"""),
                        ),
                    act = payload.act,
                )

            val outcome =
                f.runner
                    .run(withCursor, context(listOf(tool, f.starterTool))) { true }
                    .shouldBeInstanceOf<LoopRunOutcome.Completed>()

            // the first page is sent as is, with the payload's cursor; getting it back is a repeat
            received.single()[SearchResult.NEXT_PARAM].asText() shouldBe "start"
            outcome.searchStop shouldBe SearchStop.REPEATED_CURSOR
            outcome.started shouldBe 1
        }

        "a blank cursor ends the search" {
            val f = Fixture(objectMapper)
            val received = mutableListOf<JsonNode>()
            val tool = pagedSearchTool(received) { pageResult(emptyList(), next = "  ") }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            received.size shouldBe 1
            outcome.hasMorePages shouldBe false
            outcome.searchStop shouldBe SearchStop.EXHAUSTED
        }

        "a failure on page 2 stops the search, and the entities of page 1 are processed" {
            val f = Fixture(objectMapper)
            f.knownUser("a")
            val received = mutableListOf<JsonNode>()
            val tool =
                pagedSearchTool(received) {
                    if (it == null) {
                        pageResult(listOf("a"), next = "c1")
                    } else {
                        ToolExecutionResult(output = "backend down", success = false)
                    }
                }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.searchStop shouldBe SearchStop.PAGE_FAILED
            outcome.hasMorePages shouldBe true
            outcome.pages shouldBe 1
            outcome.started shouldBe 1
            outcome.summary() shouldContain "Page 2"
            outcome.summary() shouldContain "backend down"
        }

        "a search tool throwing on page 2 stops the search, and the entities of page 1 are processed" {
            val f = Fixture(objectMapper)
            f.knownUser("a")
            val received = mutableListOf<JsonNode>()
            val tool =
                pagedSearchTool(received) {
                    if (it == null) {
                        pageResult(
                            listOf("a"),
                            next = "c1",
                        )
                    } else {
                        throw IllegalStateException("backend down")
                    }
                }

            val outcome = f.run(tool).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.searchStop shouldBe SearchStop.PAGE_FAILED
            outcome.started shouldBe 1
            outcome.summary() shouldContain "Page 2"
            outcome.summary() shouldContain "backend down"
        }

        "a cancellation on page 2 propagates, and nothing is started" {
            val f = Fixture(objectMapper)
            f.knownUser("a")
            val received = mutableListOf<JsonNode>()
            val tool =
                pagedSearchTool(received) {
                    if (it == null) pageResult(listOf("a"), next = "c1") else throw CancellationException("stopped")
                }

            shouldThrow<CancellationException> { f.run(tool) }
            f.calls shouldBe emptyList()
        }

        "an interruption during the search stops fetching and starts nothing" {
            val f = Fixture(objectMapper)
            f.knownUser("a")
            val received = mutableListOf<JsonNode>()
            val tool = pagedSearchTool(received) { pageResult(listOf("a"), next = "c${received.size}") }

            val outcome =
                f.run(tool) { received.isEmpty() }.shouldBeInstanceOf<LoopRunOutcome.Completed>()

            received.size shouldBe 1
            outcome.pages shouldBe 1
            outcome.interrupted shouldBe true
            outcome.searchStop shouldBe SearchStop.INTERRUPTED
            outcome.summary() shouldContain "Interrupted during the search"
            outcome.started shouldBe 0
            f.calls shouldBe emptyList()
        }

        "null params still paginate, the cursor being the only param of the next pages" {
            val f = Fixture(objectMapper)
            listOf("a", "b").forEach { f.knownUser(it) }
            val received = mutableListOf<JsonNode>()
            val tool =
                pagedSearchTool(received) {
                    if (it == null) pageResult(listOf("a"), next = "c1") else pageResult(listOf("b"), next = null)
                }
            val nullParams =
                AgentLoopPayload(search = AgentLoopSearch(tool = "SearchTalents", params = null), act = payload.act)

            val outcome =
                f.runner
                    .run(nullParams, context(listOf(tool, f.starterTool))) { true }
                    .shouldBeInstanceOf<LoopRunOutcome.Completed>()

            received.size shouldBe 2
            received[1] shouldBe objectMapper.readTree("""{"next": "c1"}""")
            outcome.started shouldBe 2
        }

        "params that are not a JSON object abort the run before searching" {
            val f = Fixture(objectMapper)
            val tool = searchTool(listOf("a"))
            val arrayParams =
                AgentLoopPayload(
                    search = AgentLoopSearch(tool = "SearchTalents", params = objectMapper.readTree("[1, 2]")),
                    act = payload.act,
                )

            val reason = f.runner.run(arrayParams, context(listOf(tool, f.starterTool))) { true }.reason()

            reason shouldContain "must be a JSON object"
            coVerify(exactly = 0) { tool.executeWithJson(any(), any()) }
        }

        "stops starting cases when interrupted" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")

            val outcome = f.run(searchTool(listOf("alice"))) { false }.shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.interrupted shouldBe true
            outcome.started shouldBe 0
            f.calls shouldBe emptyList()
        }

        "uses targets entityId for user resolution, not root entityId" {
            val f = Fixture(objectMapper)
            // entityId root = "task-alice", targets[0].entityId = "alice"
            // The runner must call findByExternalId("alice"), NOT findByExternalId("task-alice")
            val alice = f.knownUser("alice")
            every { f.userService.findByExternalId("task-alice") } returns null // must NOT be called

            val outcome = f.run(searchTool(listOf("alice"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.started shouldBe 1
            f.calls.single().userId shouldBe alice.metadata.id
            verify(exactly = 0) { f.userService.findByExternalId("task-alice") }
            verify(exactly = 1) { f.userService.findByExternalId("alice") }
        }

        // -------------------------------------------------------------------------
        // Context handed to FreeCaseStarter
        // -------------------------------------------------------------------------

        "only the entity is handed over as the context: the end user's own context is resolved by FreeCaseStarter" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")

            val outcome = f.run(searchTool(listOf("alice"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.started shouldBe 1
            val ctx = f.calls.single().context
            ctx.fieldNames().asSequence().toList() shouldBe listOf("activeContext")
            ctx["activeContext"].single()["type"].asText() shouldBe "TALENT"
            ctx["activeContext"].single()["data"]["id"].asText() shouldBe "task-alice"
        }
    })
