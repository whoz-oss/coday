package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEventCodes
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.usage.CostRunStopped
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.FlowCollector
import mu.KLogger
import org.springframework.ai.retry.NonTransientAiException
import org.springframework.ai.retry.TransientAiException
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.function.client.WebClientResponseException
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CompletionException

/**
 * Unit tests for [emitInterruptAndFinishEvents].
 *
 * Verifies that the [QuestionEvent] emitted on [AgentInterrupt.AwaitAnswer] carries
 * exactly the fields supplied by the interrupt — in particular [QuestionEvent.userId],
 * which must flow from [AgentInterrupt.AwaitAnswer.userId] without any transformation.
 */
class AgentInterruptHandlerUnitSpec : StringSpec({

    val namespaceId: UUID = UUID.randomUUID()
    val caseId: UUID = UUID.randomUUID()
    val agentId: UUID = UUID.randomUUID()
    val logger = mockk<KLogger>(relaxed = true)

    fun buildAgent(id: UUID = agentId): Agent =
        mockk<Agent> {
            every { metadata } returns EntityMetadata(id = id)
            // Agent.id is defined as `get() = metadata.id` on the Entity interface,
            // but MockK does not automatically delegate getId() to the metadata stub.
            // Stubbing it explicitly is required whenever the production code calls agent.id.
            every { this@mockk.id } returns id
            every { name } returns "test-agent"
            every { llmProvider } returns "anthropic"
            every { llmModel } returns "claude-3"
        }

    fun http(status: Int, body: String) = WebClientResponseException(status, "error", HttpHeaders.EMPTY, body.toByteArray(), StandardCharsets.UTF_8)

    "provider failures emit coded error and finish, masking blocking messages" {
        val emitted = mutableListOf<CaseEvent>()
        val collector = FlowCollector<CaseEvent> { emitted.add(it) }
        collector.emitProviderErrorAndFinishEvents(buildAgent(), NonTransientAiException("400 - prompt is too long sk-abcdef1234567890"), namespaceId, caseId, logger)
        val error = emitted[0] as ErrorEvent
        error.errorCode shouldBe ErrorEventCodes.CONTEXT_TOO_LARGE
        error.httpStatus shouldBe 400
        error.message.contains("abcdef1234567890") shouldBe false
        emitted[1].shouldBeInstanceOf<AgentFinishedEvent>()
    }

    "streaming and blocking provider errors are classified, untyped errors are not" {
        val cases = listOf(
            RuntimeException("reactor", http(503, "down")) to (ErrorEventCodes.PROVIDER_SERVER_ERROR to 503),
            RuntimeException("reactor", http(400, "prompt is too long")) to (ErrorEventCodes.CONTEXT_TOO_LARGE to 400),
            TransientAiException("HTTP 503 - upstream overloaded") to (ErrorEventCodes.PROVIDER_SERVER_ERROR to 503),
            RuntimeException("wrapper", TransientAiException("retries exhausted")) to (ErrorEventCodes.PROVIDER_SERVER_ERROR to null),
            RuntimeException("wrapper", NonTransientAiException("HTTP 400 - prompt is too long")) to (ErrorEventCodes.CONTEXT_TOO_LARGE to 400),
        )
        cases.forEach { (exception, expected) ->
            val emitted = mutableListOf<CaseEvent>()
            FlowCollector<CaseEvent> { emitted.add(it) }.handleGenericAgentException(buildAgent(), exception, namespaceId, caseId, logger)
            val error = emitted[0] as ErrorEvent
            error.errorCode shouldBe expected.first
            error.httpStatus shouldBe expected.second
            emitted[1].shouldBeInstanceOf<AgentFinishedEvent>()
        }
        listOf(RuntimeException("500 Internal Server Error"), RuntimeException("x", CancellationException())).forEach { exception ->
            val emitted = mutableListOf<CaseEvent>()
            FlowCollector<CaseEvent> { emitted.add(it) }.handleGenericAgentException(buildAgent(), exception, namespaceId, caseId, logger)
            emitted[0].shouldBeInstanceOf<WarnEvent>()
            emitted[1].shouldBeInstanceOf<AgentFinishedEvent>()
            emitted.filterIsInstance<ErrorEvent>().size shouldBe 0
        }
    }

    fun wrap(exception: Exception, times: Int): Exception =
        (1..times).fold(exception) { cause, _ -> RuntimeException("wrapper", cause) }

    suspend fun genericEvents(exception: Exception): List<CaseEvent> {
        val emitted = mutableListOf<CaseEvent>()
        val collector = FlowCollector<CaseEvent> { emitted.add(it) }
        collector.handleGenericAgentException(buildAgent(), exception, namespaceId, caseId, logger)
        return emitted
    }

    "cancellation takes precedence over an HTTP error in either order" {
        val cancellationFirst = CancellationException().apply { initCause(http(503, "down")) }
        val httpErrorFirst = http(400, "prompt is too long").apply { initCause(CancellationException()) }

        listOf(cancellationFirst, httpErrorFirst).forEach { cause ->
            val events = genericEvents(RuntimeException("wrapper", cause))

            events.map { it::class } shouldBe listOf(WarnEvent::class, AgentFinishedEvent::class)
        }
    }

    "cancellation at element ten suppresses an HTTP error but element eleven does not" {
        fun failure(wrappers: Int): Exception {
            val response = http(503, "down").apply { initCause(wrap(CancellationException(), wrappers)) }
            return RuntimeException("wrapper", response)
        }

        genericEvents(failure(7)).map { it::class } shouldBe listOf(WarnEvent::class, AgentFinishedEvent::class)

        val events = genericEvents(failure(8))
        events.map { it::class } shouldBe listOf(ErrorEvent::class, AgentFinishedEvent::class)
        val error = events.filterIsInstance<ErrorEvent>().single()
        error.errorCode shouldBe ErrorEventCodes.PROVIDER_SERVER_ERROR
        error.httpStatus shouldBe 503
    }

    "recognizes a Spring AI provider exception at element ten but not at element eleven" {
        val providerFailure = NonTransientAiException("rejected")

        genericEvents(wrap(providerFailure, 9)).map { it::class } shouldBe listOf(ErrorEvent::class, AgentFinishedEvent::class)
        genericEvents(wrap(providerFailure, 10)).map { it::class } shouldBe listOf(WarnEvent::class, AgentFinishedEvent::class)
    }

    "cost stops within the first ten elements emit only the finished event" {
        val stops = listOf(CostRunStopped(), CompletionException(CostRunStopped()), wrap(CostRunStopped(), 9))

        stops.forEach { stop ->
            genericEvents(stop).single().shouldBeInstanceOf<AgentFinishedEvent>()
        }
    }

    "a cost stop at element eleven takes the generic warning path" {
        val events = genericEvents(wrap(CostRunStopped(), 10))

        events.map { it::class } shouldBe listOf(WarnEvent::class, AgentFinishedEvent::class)
    }

    // -----------------------------------------------------------------------
    // AwaitAnswer: QuestionEvent fields
    // -----------------------------------------------------------------------

    "emitInterruptAndFinishEvents emits AgentFinishedEvent then QuestionEvent for AwaitAnswer" {
        val emitted = mutableListOf<CaseEvent>()
        val collector = FlowCollector<CaseEvent> { emitted.add(it) }

        val interrupt = AgentInterrupt.AwaitAnswer(
            question = "What is your name?",
            questionType = QuestionType.FREE_TEXT,
        )

        collector.emitInterruptAndFinishEvents(buildAgent(), interrupt, namespaceId, caseId, logger)

        emitted.size shouldBe 2
        emitted[0].shouldBeInstanceOf<AgentFinishedEvent>()
        emitted[1].shouldBeInstanceOf<QuestionEvent>()
    }

    "QuestionEvent carries userId from AwaitAnswer when userId is non-null" {
        // This is the primary use-case: the tool has a resolved user from ToolContext
        // and stamps AwaitAnswer.userId with it. The handler must forward it verbatim
        // to the QuestionEvent so downstream consumers (push notifications, UI) know
        // which user the question is directed at.
        val userId = UUID.randomUUID()
        val emitted = mutableListOf<CaseEvent>()
        val collector = FlowCollector<CaseEvent> { emitted.add(it) }

        val interrupt = AgentInterrupt.AwaitAnswer(
            question = "Pick one?",
            questionType = QuestionType.FREE_TEXT,
            userId = userId,
        )

        collector.emitInterruptAndFinishEvents(buildAgent(), interrupt, namespaceId, caseId, logger)

        val questionEvent = emitted.filterIsInstance<QuestionEvent>().single()
        questionEvent.userId shouldBe userId
    }

    "QuestionEvent has null userId when AwaitAnswer.userId is null" {
        // When the execution context has no resolved user (webhook, system call, etc.),
        // AwaitAnswer.userId is null and the QuestionEvent must stay unaddressed.
        // No fallback is applied — null in, null out.
        val emitted = mutableListOf<CaseEvent>()
        val collector = FlowCollector<CaseEvent> { emitted.add(it) }

        val interrupt = AgentInterrupt.AwaitAnswer(
            question = "Any user can answer?",
            questionType = QuestionType.FREE_TEXT,
            userId = null,
        )

        collector.emitInterruptAndFinishEvents(buildAgent(), interrupt, namespaceId, caseId, logger)

        val questionEvent = emitted.filterIsInstance<QuestionEvent>().single()
        questionEvent.userId shouldBe null
    }

    "QuestionEvent carries question text, options and questionType from AwaitAnswer" {
        val emitted = mutableListOf<CaseEvent>()
        val collector = FlowCollector<CaseEvent> { emitted.add(it) }

        val interrupt = AgentInterrupt.AwaitAnswer(
            question = "Choose a colour",
            options = listOf("Red", "Blue"),
            questionType = QuestionType.SINGLE_CHOICE,
            userId = null,
        )

        collector.emitInterruptAndFinishEvents(buildAgent(), interrupt, namespaceId, caseId, logger)

        val questionEvent = emitted.filterIsInstance<QuestionEvent>().single()
        questionEvent.question shouldBe "Choose a colour"
        questionEvent.options shouldBe listOf("Red", "Blue")
        questionEvent.questionType shouldBe QuestionType.SINGLE_CHOICE
    }

    // -----------------------------------------------------------------------
    // AwaitAnswer: AgentFinishedEvent fields
    // -----------------------------------------------------------------------

    "AgentFinishedEvent carries agent identity from the Agent parameter" {
        val emitted = mutableListOf<CaseEvent>()
        val collector = FlowCollector<CaseEvent> { emitted.add(it) }
        val agent = buildAgent(agentId)

        collector.emitInterruptAndFinishEvents(
            agent,
            AgentInterrupt.AwaitAnswer(question = "?"),
            namespaceId,
            caseId,
            logger,
        )

        val finished = emitted.filterIsInstance<AgentFinishedEvent>().single()
        finished.agentId shouldBe agentId
        finished.agentName shouldBe "test-agent"
    }

    "QuestionEvent takes the id the tool allocated, so a frozen plan can reference it" {
        val questionId = UUID.randomUUID()
        val emitted = mutableListOf<CaseEvent>()
        val collector = FlowCollector<CaseEvent> { emitted.add(it) }

        collector.emitInterruptAndFinishEvents(
            buildAgent(),
            AgentInterrupt.AwaitAnswer(question = "Apply?", questionId = questionId),
            namespaceId,
            caseId,
            logger,
        )

        emitted.filterIsInstance<QuestionEvent>().single().id shouldBe questionId
    }
})
