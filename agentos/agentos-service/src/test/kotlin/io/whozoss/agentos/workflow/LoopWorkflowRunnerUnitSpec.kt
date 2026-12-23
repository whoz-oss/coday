package io.whozoss.agentos.workflow

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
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
import io.whozoss.agentos.casePlugin.CasePluginConfigProperties
import io.whozoss.agentos.casePlugin.CaseStarterOutput
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.logging.LogRuleAssertions.assertMarkerOnlyAtDebug
import io.whozoss.agentos.logging.LogRuleAssertions.rendered
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonObjectMapper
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

        val objectMapper = jacksonObjectMapper()
        val namespaceId: UUID = UUID.randomUUID()
        val caseId: UUID = UUID.randomUUID()
        val prompt = "This talent has not completed their profile. As their manager, I need you to help me review and improve it."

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
            forUserEnabled: Boolean = true,
        ) {
            val userService = mockk<UserService>()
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
                    limitsConfig = LimitsConfigProperties(agentLoopMaxItems = maxItems),
                    casePluginConfig = CasePluginConfigProperties(forUserEnabled = forUserEnabled),
                )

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

        fun context(
            tools: Collection<StandardTool<*>>,
            user: User? = triggerUser,
            caseEvents: List<CaseEvent> = emptyList(),
        ) = LoopRunContext(
            namespaceId = namespaceId,
            caseId = caseId,
            agentName = "loop-agent",
            triggerUser = user,
            tools = tools,
            caseEvents = caseEvents,
        )

        /** Runs with the search tool and the `FreeCaseStarter` stand-in both available, as a configured loop is. */
        suspend fun Fixture.run(
            search: StandardTool<*>,
            shouldContinue: () -> Boolean = { true },
        ): LoopRunOutcome = runner.run(payload, context(listOf(search, starterTool)), shouldContinue)

        fun LoopRunOutcome.reason(): String = shouldBeInstanceOf<LoopRunOutcome.Aborted>().reason

        fun LoopRunOutcome.logReason(): String = shouldBeInstanceOf<LoopRunOutcome.Aborted>().logReason

        /**
         * Runs [block] and returns every event the runner wrote, at DEBUG and above: DEBUG is enabled explicitly, so that
         * a DEBUG-only line is seen and an assertion on "nothing above DEBUG" cannot pass because the line was never written.
         */
        suspend fun capturingLogs(block: suspend () -> Unit): List<ILoggingEvent> {
            val logger = LoggerFactory.getLogger(LoopWorkflowRunnerService::class.java) as Logger
            val previousLevel = logger.level
            logger.level = Level.DEBUG
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            try {
                block()
            } finally {
                logger.detachAppender(appender)
                appender.stop()
                logger.level = previousLevel
            }
            return appender.list.toList()
        }

        /** The events at INFO or above: what an operator sees with the default configuration. */
        fun List<ILoggingEvent>.aboveDebug(): List<ILoggingEvent> = filter { it.level.isGreaterOrEqual(Level.INFO) }

        // -------------------------------------------------------------------------
        // Guards
        // -------------------------------------------------------------------------

        "aborts without a triggering user" {
            val f = Fixture(objectMapper)

            f.runner
                .run(payload, context(listOf(searchTool(listOf("a")), f.starterTool), user = null)) { true }
                .reason() shouldContain "identified user"
        }

        "aborts, naming the setting, when the instance does not enable starting cases for other users: nothing is searched nor started" {
            val f = Fixture(objectMapper, forUserEnabled = false)
            val search = searchTool(listOf("alice"))

            val reason = f.run(search).reason()

            reason shouldContain "agentos.case-plugin.for-user-enabled"
            reason shouldContain "AGENTOS_CASE_PLUGIN_FOR_USER_ENABLED"
            coVerify(exactly = 0) { search.executeWithJson(any(), any()) }
            f.calls shouldBe emptyList()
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

        "the log reason of a search that throws carries the exception class, never its message" {
            val tool = mockk<StandardTool<*>>()
            every { tool.name } returns "SearchTalents"
            coEvery { tool.executeWithJson(any(), any()) } throws IllegalStateException("backend down for Jane Doe")

            val logged =
                capturingLogs {
                    val outcome = Fixture(objectMapper).run(tool)

                    outcome.reason() shouldContain "Jane Doe"
                    outcome.logReason() shouldContain "IllegalStateException"
                    outcome.logReason() shouldNotContain "Jane Doe"
                }

            // not vacuous: the ERROR line with the exception class exists, then the marker is only at DEBUG
            logged.aboveDebug().any { it.level == Level.ERROR && it.formattedMessage.contains("IllegalStateException") } shouldBe true
            logged.assertMarkerOnlyAtDebug("Jane Doe")
        }

        "the log reason of a failed search carries the error type and the output length, never the output" {
            val marker = "HR-OUTPUT-MARKER-salary-91000"
            val tool = mockk<StandardTool<*>>()
            every { tool.name } returns "SearchTalents"
            coEvery { tool.executeWithJson(any(), any()) } returns
                ToolExecutionResult.error(marker, errorType = "BACKEND_ERROR")

            val outcome = Fixture(objectMapper).run(tool)

            outcome.reason() shouldContain marker
            outcome.logReason() shouldNotContain marker
            outcome.logReason() shouldContain "BACKEND_ERROR"
            outcome.logReason() shouldContain "${marker.length} chars"
        }

        "a search without structured output logs the output length only" {
            val marker = "HR-OUTPUT-MARKER-no-structure"
            val tool = mockk<StandardTool<*>>()
            every { tool.name } returns "SearchTalents"
            coEvery { tool.executeWithJson(any(), any()) } returns ToolExecutionResult(output = marker, success = true)

            val logged =
                capturingLogs {
                    val outcome = Fixture(objectMapper).run(tool)

                    outcome.reason() shouldContain marker
                    outcome.logReason() shouldNotContain marker
                }

            logged.aboveDebug().forEach { it.rendered() shouldNotContain marker }
            logged.aboveDebug().any { it.formattedMessage.contains("${marker.length} chars") } shouldBe true
        }

        "a search output that does not parse logs the class of the error, never the quoted values" {
            val marker = "QUOTED-VALUE-MARKER-4242"
            val tool = mockk<StandardTool<*>>()
            every { tool.name } returns "SearchTalents"
            // `data` must be a list: Jackson quotes the offending value in its error message
            coEvery { tool.executeWithJson(any(), any()) } returns
                ToolExecutionResult(
                    output = "x",
                    success = true,
                    structuredOutput = objectMapper.readTree("""{"data": "$marker"}"""),
                )

            val logged =
                capturingLogs {
                    val outcome = Fixture(objectMapper).run(tool)

                    outcome.logReason() shouldNotContain marker
                }

            // not vacuous: the ERROR line exists, and so does the DEBUG line that carries the throwable
            logged.aboveDebug().any { it.level == Level.ERROR && it.formattedMessage.contains("Unparseable SearchResult") } shouldBe true
            logged.any { it.level == Level.DEBUG && it.formattedMessage.contains("Unparseable SearchResult") && it.throwableProxy != null } shouldBe true
            // message and whole cause chain, and no throwable at all above DEBUG (Jackson may quote the value in its message)
            logged.aboveDebug().forEach {
                it.rendered() shouldNotContain marker
                it.throwableProxy shouldBe null
            }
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

        "FreeCaseStarter is called as the triggering user, in the loop's namespace and with the loop's case events" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            val loopEvents = listOf<CaseEvent>(WarnEvent(namespaceId = namespaceId, caseId = caseId, message = "x"))

            f.runner.run(payload, context(listOf(searchTool(listOf("alice")), f.starterTool), caseEvents = loopEvents)) { true }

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

            outcome.unknownUser shouldBe 1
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

            outcome.unknownUser shouldBe 1
            outcome.started shouldBe 0
            f.calls shouldBe emptyList()
        }

        "skips entities without a matching AgentOS user (target present but unknown)" {
            val f = Fixture(objectMapper)
            // targets[0].entityId = "ghost" but no user registered with that external id
            every { f.userService.findByExternalId("ghost") } returns null

            val outcome = f.run(searchTool(listOf("ghost"))).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.unknownUser shouldBe 1
            outcome.started shouldBe 0
            f.calls shouldBe emptyList()
        }

        "no log line above DEBUG names a Whoz entityId, the target user id, or a tool output; items are identified by position" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            every { f.userService.findByExternalId("ghost") } returns null
            f.knownUser("carol")
            f.knownUser("dave")
            val answers =
                ArrayDeque(
                    listOf(
                        f.success(UUID.randomUUID()),
                        ToolExecutionResult.error("OUTPUT-MARKER-agent-not-deployed", errorType = "AGENT_NOT_AVAILABLE"),
                        ToolExecutionResult.error("OUTPUT-MARKER-refused", errorType = "FORBIDDEN"),
                    ),
                )
            f.answer = { answers.removeFirst().also { if (it.success) f.startedIds += UUID.fromString(it.metadata["caseId"] as String) } }

            val logged =
                capturingLogs {
                    // alice: started, ghost: unknown user, carol: agent not available, dave: refused
                    f.run(searchTool(listOf("alice", "ghost", "carol", "dave")))
                }

            logged.aboveDebug().isNotEmpty() shouldBe true
            logged.aboveDebug().forEach {
                val text = it.rendered()
                listOf("task-alice", "task-ghost", "task-carol", "task-dave", "alice", "ghost", "carol", "dave", "OUTPUT-MARKER")
                    .forEach { secret -> text shouldNotContain secret }
            }
            // the position and our own ids make the lines traceable
            logged.aboveDebug().any { it.formattedMessage.contains("item #2/4") } shouldBe true
            logged.aboveDebug().any { it.formattedMessage.contains("loopCase=$caseId") } shouldBe true
            logged.aboveDebug().any { it.formattedMessage.contains("Started case ${f.startedIds.single()} for item #1/4") } shouldBe true
        }

        "a FreeCaseStarter that throws logs the class of the exception, never its message" {
            val f = Fixture(objectMapper)
            f.knownUser("alice")
            f.answer = { error("context lookup failed for Jane Doe") }

            val logged = capturingLogs { f.run(searchTool(listOf("alice"))) }

            // not vacuous: the ERROR line with the exception class exists, then the marker is only at DEBUG
            logged.aboveDebug().any { it.level == Level.ERROR && it.formattedMessage.contains("IllegalStateException") } shouldBe true
            logged.assertMarkerOnlyAtDebug("Jane Doe")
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

        "reports that more pages exist" {
            val f = Fixture(objectMapper)

            val outcome = f.run(searchTool(emptyList(), next = "cursor-2")).shouldBeInstanceOf<LoopRunOutcome.Completed>()

            outcome.hasMorePages shouldBe true
            outcome.summary() shouldContain "only the first page"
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
            ctx.propertyNames().toList() shouldBe listOf("activeContext")
            ctx["activeContext"].single()["type"].asText() shouldBe "TALENT"
            ctx["activeContext"].single()["data"]["id"].asText() shouldBe "task-alice"
        }
    })
