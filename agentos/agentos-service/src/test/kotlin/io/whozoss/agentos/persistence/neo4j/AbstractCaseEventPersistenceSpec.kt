package io.whozoss.agentos.persistence.neo4j

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.AgentLoop
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventRepository
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.LoopToolErrorCode
import io.whozoss.agentos.caseEvent.LoopToolRequestRepository
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.casePlugin.CaseStarterService
import io.whozoss.agentos.casePlugin.FreeCaseStarterForUserTool
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.scheduledPrompt.ExecutionWindowService
import io.whozoss.agentos.scheduledPrompt.SchedulerProperties
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextProvider
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextResult
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.workflow.LoopRunContext
import io.whozoss.agentos.workflow.LoopToolExecutionProperties
import io.whozoss.agentos.workflow.LoopToolExecutor
import io.whozoss.agentos.workflow.LoopToolQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared case-event persistence contract tests.
 *
 * Subclasses activate a specific persistence mode (Testcontainers or embedded)
 * and inherit all test cases, ensuring both modes satisfy the same contract.
 *
 * A [Case] node must exist before events are saved because
 * [io.whozoss.agentos.caseEvent.CaseEventNodeNeo4jRepository.linkEventToCase] does a MATCH on the Case node
 * to create the BELONGS_TO edge. [caseRepo] and [namespaceRepo] are used to
 * pre-create the required parent nodes.
 */
abstract class AbstractCaseEventPersistenceSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired
    lateinit var repo: CaseEventRepository

    @Autowired
    lateinit var loopRequests: LoopToolRequestRepository

    @Autowired
    lateinit var caseEvents: CaseEventService

    @Autowired
    lateinit var executionWindow: ExecutionWindowService

    @Autowired
    lateinit var schedulerProperties: SchedulerProperties

    @Autowired
    lateinit var caseRepo: CaseRepository

    @Autowired
    lateinit var namespaceRepo: NamespaceRepository

    @Autowired
    lateinit var driver: Driver

    fun namespace() = Namespace(metadata = EntityMetadata(), name = "test-ns")

    fun case(namespaceId: UUID) = Case(metadata = EntityMetadata(), namespaceId = namespaceId, status = CaseStatus.CREATED)

    fun msgEvent(
        caseId: UUID,
        text: String = "hello",
    ) = MessageEvent(
        metadata = EntityMetadata(),
        namespaceId = UUID.randomUUID(),
        caseId = caseId,
        actor = Actor(id = "u1", displayName = "User", role = ActorRole.USER),
        content = listOf(MessageContent.Text(text)),
    )

    fun statusEvent(
        caseId: UUID,
        status: CaseStatus = CaseStatus.RUNNING,
    ) = CaseStatusEvent(
        metadata = EntityMetadata(),
        namespaceId = UUID.randomUUID(),
        caseId = caseId,
        status = status,
    )

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "save and findByIds returns the same MessageEvent" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val e = repo.save(msgEvent(case.id))
            val found = repo.findByIds(listOf(e.id))
            found shouldHaveSize 1
            found.first().id shouldBe e.id
            found.first().shouldBeInstanceOf<MessageEvent>()
            (found.first() as MessageEvent).actor.id shouldBe "u1"
        }

        "CaseStatusEvent round-trips correctly" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val e = repo.save(statusEvent(case.id, status = CaseStatus.IDLE))
            val found = repo.findByIds(listOf(e.id))
            found.first().shouldBeInstanceOf<CaseStatusEvent>()
            (found.first() as CaseStatusEvent).status shouldBe CaseStatus.IDLE
        }

        "ToolRequestEvent and ToolResponseEvent round-trip correctly" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            repo.save(
                ToolRequestEvent(
                    metadata = EntityMetadata(),
                    namespaceId = ns.id,
                    caseId = case.id,
                    toolRequestId = "req-1",
                    toolName = "get_time",
                    args = "{\"timezone\":\"UTC\"}",
                ),
            )
            repo.save(
                ToolResponseEvent(
                    metadata = EntityMetadata(),
                    namespaceId = ns.id,
                    caseId = case.id,
                    toolRequestId = "req-1",
                    toolName = "get_time",
                    output = MessageContent.Text("2026-01-01T00:00:00Z"),
                    success = true,
                ),
            )
            val found = repo.findByParent(case.id)
            found shouldHaveSize 2
            found.filterIsInstance<ToolRequestEvent>() shouldHaveSize 1
            found.filterIsInstance<ToolResponseEvent>() shouldHaveSize 1
        }

        "agent loop claims are exclusive and expired leases fence old workers without replaying a started tool" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id).copy(status = CaseStatus.RUNNING))
            val request = ToolRequestEvent(
                namespaceId = ns.id,
                caseId = case.id,
                toolRequestId = "loop-request",
                toolName = "case__FreeCaseStarterForUser",
                args = "{}",
            )
            val legacy = request.copy(metadata = EntityMetadata(), toolRequestId = "legacy-request")
            repo.save(legacy)
            val userId = UUID.randomUUID()
            val agentId = UUID.randomUUID()
            fun expireLease() {
                driver.session().use { session ->
                    session.run(
                        $$"""
                        MATCH (x:LoopToolExecution {requestId: $id})
                        SET x.availableAt = datetime.realtime() - duration('PT1S')
                        """,
                        mapOf("id" to request.id.toString()),
                    ).consume()
                }
            }

            loopRequests.enqueue(listOf(request), userId, agentId, "loop").single().id shouldBe request.id
            val reEnqueued = loopRequests.enqueue(listOf(request.copy(args = "updated")), userId, agentId, "loop")
            reEnqueued.single().args shouldBe "{}"
            val first = coroutineScope {
                List(2) { async(Dispatchers.IO) { loopRequests.claimBatch(LEASE_MS, 5) } }
                    .awaitAll().flatten().single()
            }
            first.event.id shouldBe request.id
            first.userId shouldBe userId
            first.agentId shouldBe agentId
            expireLease()

            val recovered = loopRequests.claimBatch(LEASE_MS, 5).single()
            recovered.executionStarted shouldBe false
            loopRequests.begin(first) shouldBe false
            loopRequests.begin(recovered) shouldBe true
            expireLease()

            val started = loopRequests.claimBatch(LEASE_MS, 5).single()
            started.executionStarted shouldBe true
            loopRequests.begin(started) shouldBe false
            loopRequests.complete(recovered, ToolExecutionResult.success("stale")) shouldBe null
            val response = loopRequests.complete(started, LoopToolRequestRepository.uncertainResult())
            loopRequests.responses(listOf(request)).single().also {
                it.id shouldBe response?.id
                it.toolMetadata[LoopToolRequestRepository.ERROR_TYPE_KEY] shouldBe
                    LoopToolErrorCode.OUTCOME_UNKNOWN.name
            }
            loopRequests.claimBatch(LEASE_MS, 5).shouldBeEmpty()
        }

        "rewriting or soft-deleting a queued request through the event repository does not touch its execution" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id).copy(status = CaseStatus.RUNNING))
            val request = ToolRequestEvent(
                namespaceId = ns.id, caseId = case.id, toolRequestId = "queued", toolName = "tool", args = "{}",
            )
            loopRequests.enqueue(listOf(request), UUID.randomUUID(), UUID.randomUUID(), "loop").single().id shouldBe request.id
            val claim = loopRequests.claimBatch(LEASE_MS, 5).single()

            // The SDN save path rebuilds the node from the domain event: it must leave the lease alone.
            repo.save(request)
            loopRequests.renew(claim, LEASE_MS) shouldBe true
            loopRequests.begin(claim) shouldBe true

            // A soft delete of the event fences the execution: no renewal, and no re-claim after expiry.
            repo.delete(request.id).shouldBeTrue()
            loopRequests.renew(claim, LEASE_MS) shouldBe false
            driver.session().use { session ->
                session.run(
                    $$"""
                    MATCH (x:LoopToolExecution {requestId: $id})
                    SET x.availableAt = datetime.realtime() - duration('PT1S')
                    """,
                    mapOf("id" to request.id.toString()),
                ).consume()
            }
            loopRequests.claimBatch(LEASE_MS, 5).shouldBeEmpty()
        }

        "cancelling a loop batch writes terminal responses and prevents calls from starting" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id).copy(status = CaseStatus.RUNNING))
            val requests = List(2) { i ->
                ToolRequestEvent(
                    namespaceId = ns.id, caseId = case.id, toolRequestId = "req-$i", toolName = "tool", args = null,
                )
            }
            loopRequests.enqueue(requests, UUID.randomUUID(), UUID.randomUUID(), "loop")
            val claims = loopRequests.claimBatch(LEASE_MS, 5)
            claims shouldHaveSize 2
            loopRequests.begin(claims.first()) shouldBe true

            val responses = loopRequests.cancel(requests).associateBy { it.toolRequestId }
            val startedResponse = responses.getValue(claims.first().event.toolRequestId)
            startedResponse.toolMetadata[LoopToolRequestRepository.ERROR_TYPE_KEY] shouldBe
                LoopToolErrorCode.OUTCOME_UNKNOWN.name
            responses.getValue(claims.last().event.toolRequestId).success shouldBe false
            loopRequests.begin(claims.last()) shouldBe false
            loopRequests.renew(claims.first(), LEASE_MS) shouldBe false
            loopRequests.cancel(requests).shouldBeEmpty()
            loopRequests.responses(requests).map { it.id }.toSet() shouldBe responses.values.map { it.id }.toSet()
        }

        "a batch can finish on separate workers using the original case and triggering user" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id).copy(status = CaseStatus.RUNNING))
            val user = User(externalId = "trigger", email = "trigger@example.org")
            val agentId = UUID.randomUUID()
            val mapper = ObjectMapper()
            val tool = mockk<StandardTool<*>>()
            every { tool.name } returns "starter"
            val bothStarted = CompletableDeferred<Unit>()
            val started = AtomicInteger()
            coEvery { tool.executeWithJson(any(), any()) } coAnswers {
                val context = secondArg<ToolContext>()
                context.userId shouldBe user.id
                context.userExternalId shouldBe user.externalId
                context.caseId shouldBe case.id
                context.namespaceId shouldBe ns.id
                if (started.incrementAndGet() == 2) bothStarted.complete(Unit)
                bothStarted.await()
                val output = mapper.readTree("""{"id":"${context.toolRequestId}"}""")
                ToolExecutionResult.success("ok", structuredOutput = output)
            }
            val agent = AgentLoop(EntityMetadata(id = agentId), "loop", mapper, mockk(), listOf(tool), user)
            val agents = mockk<AgentService>()
            coEvery { agents.findAgentByName("loop", any(), any()) } coAnswers {
                secondArg<AgentExecutionContext>().userId shouldBe user.id
                agent
            }
            val requests = List(2) { i ->
                ToolRequestEvent(
                    namespaceId = ns.id, caseId = case.id, toolRequestId = "req-$i", toolName = "starter", args = "{}",
                )
            }
            val published = mutableListOf<CaseEvent>()
            val context = LoopRunContext(ns.id, case.id, "loop", user, listOf(tool), agentId, UUID.randomUUID()) {
                published.add(it)
            }
            val properties = LoopToolExecutionProperties(workerCount = 1, emptyPollDelayMs = 20, resultPollDelayMs = 20)
            val workers = List(2) {
                newExecutor(agents, properties)
            }
            try {
                workers.forEach(LoopToolExecutor::start)
                val queue = LoopToolQueue(loopRequests, properties)
                val results = withTimeout(10_000) { queue.execute(requests, context) { true } }
                results.mapValues { it.value.structuredOutput?.get("id")?.asText() } shouldBe
                    requests.associate { it.toolRequestId to it.toolRequestId }
                published.filterIsInstance<ToolRequestEvent>().map { it.id } shouldBe requests.map { it.id }
                published.filterIsInstance<ToolResponseEvent>() shouldHaveSize 2
            } finally {
                workers.forEach(LoopToolExecutor::stop)
            }
        }

        "a timed-out ACT interrupts its blocking context provider and frees the only worker for the next request" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id).copy(status = CaseStatus.RUNNING))
            val user = User(externalId = "trigger", email = "trigger@example.org")
            val agentId = UUID.randomUUID()
            val mapper = jacksonObjectMapper()
            val unblock = CountDownLatch(1)
            val providerEntered = CompletableDeferred<Unit>()
            val interruptions = AtomicInteger()
            val providerCalls = AtomicInteger()
            val provider = mockk<UserContextProvider>()
            every { provider.provideUserContext(user.externalId, ns.id) } answers {
                if (providerCalls.incrementAndGet() == 1) {
                    providerEntered.complete(Unit)
                    try {
                        unblock.await()
                    } catch (e: InterruptedException) {
                        interruptions.incrementAndGet()
                        throw e
                    }
                }
                UserContextResult.Success(null)
            }
            val cases = mockk<CaseService> {
                every { findById(case.id, false) } returns case
                every { create(any()) } answers { firstArg() }
                every { addMessage(any(), any(), any(), any(), any()) } returns Unit
            }
            val starter = CaseStarterService(
                caseService = cases,
                userService = mockk<UserService> { every { findById(user.id) } returns user },
                agentConfigService = mockk<AgentConfigService> {
                    every { findDeployedByNamespaceIdAndUserIdAndName(ns.id, user.id, "Reporter") } returns
                        listOf(AgentConfig(namespaceId = ns.id, name = "Reporter"))
                },
                permissionService = mockk<PermissionService>(relaxUnitFun = true),
                userSessionContextResolver = UserSessionContextResolver(provider),
            )
            val tool = FreeCaseStarterForUserTool("case", starter)
            val agent = AgentLoop(EntityMetadata(id = agentId), "loop", mapper, mockk(), listOf(tool), user)
            val agents = mockk<AgentService> { coEvery { findAgentByName("loop", any(), any()) } returns agent }
            fun request(prompt: String): ToolRequestEvent {
                val input = FreeCaseStarterForUserTool.Input("Reporter", prompt, user.id.toString())
                return ToolRequestEvent(
                    namespaceId = ns.id,
                    caseId = case.id,
                    toolRequestId = prompt,
                    toolName = tool.name,
                    args = mapper.writeValueAsString(input),
                )
            }
            val blocked = request("blocked")
            val next = request("next")
            val properties = timeoutProperties()
            val context = LoopRunContext(ns.id, case.id, "loop", user, listOf(tool), agentId, UUID.randomUUID()) {}
            val queue = LoopToolQueue(loopRequests, properties)
            val worker = newExecutor(agents, properties)
            try {
                worker.start()
                withTimeout(8_000) {
                    val firstResult = async { queue.execute(listOf(blocked), context) { true } }
                    providerEntered.await()
                    val nextResult = queue.execute(listOf(next), context) { true }

                    firstResult.await().getValue(blocked.toolRequestId).also {
                        it.errorType shouldBe LoopToolErrorCode.OUTCOME_UNKNOWN.name
                        it.output shouldContain "timed out after 2000 ms"
                    }
                    nextResult.getValue(next.toolRequestId).success shouldBe true
                }
                interruptions.get() shouldBe 1
                providerCalls.get() shouldBe 2
                verify(exactly = 1) { cases.create(match { it.title == "next" }) }
                verify(exactly = 0) { cases.create(match { it.title == "blocked" }) }
                loopRequests.responses(listOf(blocked, next)) shouldHaveSize 2
                loopRequests.claimBatch(LEASE_MS, 5).shouldBeEmpty()
            } finally {
                worker.stop()
                unblock.countDown()
            }
        }

        "a timeout before invocation is persisted even while tool resolution is blocked" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id).copy(status = CaseStatus.RUNNING))
            val user = User(externalId = "trigger", email = "trigger@example.org")
            val agentId = UUID.randomUUID()
            val releaseResolution = CountDownLatch(1)
            val resolutionStarted = CompletableDeferred<Unit>()
            val tool = mockk<StandardTool<*>> { every { name } returns "tool" }
            val agent = AgentLoop(EntityMetadata(id = agentId), "loop", ObjectMapper(), mockk(), listOf(tool), user)
            val agents = mockk<AgentService> {
                coEvery { findAgentByName("loop", any(), any()) } coAnswers {
                    resolutionStarted.complete(Unit)
                    releaseResolution.await()
                    agent
                }
            }
            val request = ToolRequestEvent(
                namespaceId = ns.id, caseId = case.id, toolRequestId = "before-start", toolName = "tool", args = null,
            )
            val properties = timeoutProperties()
            val context = LoopRunContext(ns.id, case.id, "loop", user, listOf(tool), agentId, UUID.randomUUID()) {}
            val worker = newExecutor(agents, properties)
            try {
                worker.start()
                val queue = LoopToolQueue(loopRequests, properties)
                val result = withTimeout(8_000) {
                    val queued = async { queue.execute(listOf(request), context) { true } }
                    resolutionStarted.await()
                    queued.await()
                }
                result.getValue(request.toolRequestId).errorType shouldBe LoopToolErrorCode.TIMEOUT.name
                loopRequests.claimBatch(LEASE_MS, 5).shouldBeEmpty()
            } finally {
                worker.stop()
                releaseResolution.countDown()
            }
            coVerify(exactly = 0) { tool.executeWithJson(any(), any()) }
        }

        "findByParent returns events ordered by timestamp then id" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val saved = (1..5).map { repo.save(msgEvent(case.id, "message $it")) }
            val found = repo.findByParent(case.id)
            found shouldHaveSize 5
            val expectedIds = saved.sortedWith(compareBy({ it.timestamp }, { it.id })).map { it.id }
            found.map { it.id } shouldBe expectedIds
        }

        "findByParent isolates events between cases" {
            val ns = namespaceRepo.save(namespace())
            val case1 = caseRepo.save(case(ns.id))
            val case2 = caseRepo.save(case(ns.id))
            repo.save(msgEvent(case1.id))
            repo.save(msgEvent(case1.id))
            repo.save(msgEvent(case2.id))
            repo.findByParent(case1.id) shouldHaveSize 2
            repo.findByParent(case2.id) shouldHaveSize 1
        }

        "soft delete removes event from findByIds and findByParent" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val e = repo.save(msgEvent(case.id))
            repo.delete(e.id).shouldBeTrue()
            repo.findByIds(listOf(e.id)).shouldBeEmpty()
            repo.findByParent(case.id).shouldBeEmpty()
        }

        "double delete returns false" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val e = repo.save(msgEvent(case.id))
            repo.delete(e.id).shouldBeTrue()
            repo.delete(e.id).shouldBeFalse()
        }

        "saving events does not overwrite Case node properties" {
            // Regression: previously CaseNode.stub() wrote empty status/title onto
            // the existing Case node when saving via the @Relationship field.
            val ns = namespaceRepo.save(namespace())
            val savedCase = caseRepo.save(case(ns.id).copy(status = CaseStatus.RUNNING))
            repo.save(msgEvent(savedCase.id))
            repo.save(msgEvent(savedCase.id))
            val found = caseRepo.findByIds(listOf(savedCase.id))
            found shouldHaveSize 1
            found.first().status shouldBe CaseStatus.RUNNING
        }

        "findLastMessageTimestamps returns the most recent MessageEvent timestamp per case" {
            val ns = namespaceRepo.save(namespace())
            val case1 = caseRepo.save(case(ns.id))
            val case2 = caseRepo.save(case(ns.id))
            val case3 = caseRepo.save(case(ns.id))
            // case1: two messages — only the later one should be returned
            val early = repo.save(msgEvent(case1.id, "first"))
            val late = repo.save(msgEvent(case1.id, "second"))
            // case2: one message
            val only = repo.save(msgEvent(case2.id, "only"))
            // case3: no messages — should be absent from the result

            val result = repo.findLastMessageTimestamps(listOf(case1.id, case2.id, case3.id))

            result.keys shouldBe setOf(case1.id, case2.id)
            result[case1.id] shouldBe late.timestamp
            result[case2.id] shouldBe only.timestamp
        }

        "findLastMessageTimestamps returns empty map when caseIds is empty" {
            repo.findLastMessageTimestamps(emptyList()).values.shouldBeEmpty()
        }

        "deleteByParent removes all events for a case" {
            val ns = namespaceRepo.save(namespace())
            val case1 = caseRepo.save(case(ns.id))
            val case2 = caseRepo.save(case(ns.id))
            repo.save(msgEvent(case1.id))
            repo.save(msgEvent(case1.id))
            repo.save(msgEvent(case2.id))
            val deleted = repo.deleteByParent(case1.id)
            deleted shouldBe 2
            repo.findByParent(case1.id).shouldBeEmpty()
            repo.findByParent(case2.id) shouldHaveSize 1
        }
    }

    private fun newExecutor(
        agentService: AgentService,
        properties: LoopToolExecutionProperties,
    ) = LoopToolExecutor(
        loopToolRequestRepository = loopRequests,
        caseRepository = caseRepo,
        caseEventService = caseEvents,
        agentService = agentService,
        subCaseManager = mockk(),
        properties = properties,
        executionWindowService = executionWindow,
        schedulerProperties = schedulerProperties,
        caseService = mockk(),
    )

    private fun timeoutProperties(): LoopToolExecutionProperties {
        val source = MapConfigurationPropertySource(
            mapOf(
                "agentos.loop.tools.worker-count" to "1",
                "agentos.loop.tools.empty-poll-delay-ms" to "20",
                "agentos.loop.tools.result-poll-delay-ms" to "20",
                "agentos.loop.tools.execution-timeout-ms" to "2000",
            ),
        )
        return Binder(source).bind("agentos.loop.tools", Bindable.of(LoopToolExecutionProperties::class.java)).get()
    }

    private companion object {
        const val LEASE_MS = 60_000L
    }
}
