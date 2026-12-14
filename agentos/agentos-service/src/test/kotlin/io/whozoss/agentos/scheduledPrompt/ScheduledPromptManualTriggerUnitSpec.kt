package io.whozoss.agentos.scheduledPrompt

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerUnit
import io.whozoss.agentos.sdk.entity.EntityMetadata
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Unit tests for [ScheduledPromptManualTrigger] ("run now").
 *
 * In-memory repositories and a fixed clock, with a real [ScheduledPromptExecutor] so that
 * materialisation behaves as in production (same pattern as [SchedulerScannerUnitSpec]).
 *
 * Fixed "now": 2026-01-01 09:00:00 UTC.
 */
class ScheduledPromptManualTriggerUnitSpec : StringSpec() {
    private val nowInstant = Instant.parse("2026-01-01T09:00:00Z")
    private val clock = Clock.fixed(nowInstant, ZoneOffset.UTC)
    private val properties = SchedulerProperties()

    private val agentId: UUID = UUID.randomUUID()
    private val promptId: UUID = UUID.randomUUID()
    private val namespaceId: UUID = UUID.randomUUID()
    private val futureSlot = Instant.parse("2026-01-02T08:00:00Z")

    private val activeAgent = AgentConfig(
        metadata = EntityMetadata(id = agentId, version = 0L),
        namespaceId = null,
        name = "test-agent",
        enabled = true,
    )

    private fun agentService(agent: AgentConfig?): AgentConfigService =
        mockk<AgentConfigService>().also { every { it.findById(agentId) } returns agent }

    private fun insertPrompt(
        repo: InMemoryScheduledPromptRepository,
        enabled: Boolean = true,
        nsId: UUID? = namespaceId,
    ): ScheduledPrompt =
        repo.save(
            ScheduledPrompt(
                metadata = EntityMetadata(id = UUID.randomUUID()),
                namespaceId = nsId,
                agentConfigId = agentId,
                promptTemplateId = promptId,
                name = "sp-${UUID.randomUUID().toString().take(6)}",
                recurrence = Recurrence(unit = SchedulerUnit.WEEK, timeUtc = LocalTime.of(8, 0)),
                planning = Planning(startDate = LocalDate.of(2026, 1, 1)),
                enabled = enabled,
                nextRunAt = futureSlot,
            ),
        )

    private class Fixture(
        val promptRepo: InMemoryScheduledPromptRepository,
        val runRepo: InMemoryScheduledPromptRunRepository,
        val trigger: ScheduledPromptManualTrigger,
    )

    /** [targetUsers] > 0 makes materialisation create that many UserRuns, so the run ends RUNNING. */
    private fun fixture(
        agent: AgentConfig? = activeAgent,
        targetUsers: Int = 1,
        failingMaterialize: Boolean = false,
    ): Fixture {
        val promptRepo = InMemoryScheduledPromptRepository()
        val runRepo = InMemoryScheduledPromptRunRepository()
        val users = List(targetUsers) { UUID.randomUUID() }.toSet()
        val userRunRepo = InMemoryScheduledPromptUserRunRepository { _, _ -> users }
        runRepo.userRunRepository = userRunRepo
        val realExecutor = ScheduledPromptExecutor(
            scheduledPromptRepository = promptRepo,
            runRepository = runRepo,
            userRunRepository = userRunRepo,
            promptService = mockk(relaxed = true),
            agentConfigService = mockk(relaxed = true),
            caseService = mockk(relaxed = true),
            objectMapper = jacksonObjectMapper(),
            permissionService = mockk(relaxed = true),
            userService = mockk(relaxed = true),
            userSessionContextResolver = UserSessionContextResolver(),
            properties = properties,
            clock = clock,
            caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
        )
        val executor = when {
            failingMaterialize -> mockk<ScheduledPromptExecutor>().also {
                every { it.materialize(any(), any(), any()) } throws IllegalStateException("boom")
            }
            else -> realExecutor
        }
        val trigger = ScheduledPromptManualTrigger(
            scheduledPromptRepository = promptRepo,
            runRepository = runRepo,
            agentConfigService = agentService(agent),
            executor = executor,
            clock = clock,
        )
        return Fixture(promptRepo, runRepo, trigger)
    }

    init {
        "runNow inserts a MANUAL run for now, materialises it and leaves the schedule untouched" {
            val f = fixture()
            val sp = insertPrompt(f.promptRepo)

            val run = f.trigger.runNow(sp.id)

            run.trigger shouldBe RunTrigger.MANUAL
            run.scheduledFor shouldBe nowInstant
            run.status shouldBe RunStatus.RUNNING
            f.runRepo.all() shouldHaveSize 1
            val stored = f.promptRepo.findById(sp.id)!!
            stored.nextRunAt shouldBe futureSlot
            stored.enabled shouldBe true
        }

        "runNow ends DONE when the prompt has no target user" {
            val f = fixture(targetUsers = 0)
            val sp = insertPrompt(f.promptRepo)

            f.trigger.runNow(sp.id).status shouldBe RunStatus.DONE
        }

        "runNow works on a disabled prompt and keeps it disabled" {
            val f = fixture()
            val sp = insertPrompt(f.promptRepo, enabled = false)

            val run = f.trigger.runNow(sp.id)

            run.status shouldBe RunStatus.RUNNING
            f.promptRepo.findById(sp.id)!!.enabled shouldBe false
        }

        "runNow on an unknown id throws ResourceNotFoundException" {
            val f = fixture()

            shouldThrow<ResourceNotFoundException> { f.trigger.runNow(UUID.randomUUID()) }
            f.runRepo.all().shouldBeEmpty()
        }

        "runNow on a platform prompt throws UnprocessableEntityException" {
            val f = fixture()
            val sp = insertPrompt(f.promptRepo, nsId = null)

            shouldThrow<UnprocessableEntityException> { f.trigger.runNow(sp.id) }
            f.runRepo.all().shouldBeEmpty()
        }

        "runNow with a deleted agent throws UnprocessableEntityException and does not disable the prompt" {
            val f = fixture(agent = null)
            val sp = insertPrompt(f.promptRepo)

            shouldThrow<UnprocessableEntityException> { f.trigger.runNow(sp.id) }
            f.runRepo.all().shouldBeEmpty()
            f.promptRepo.findById(sp.id)!!.enabled shouldBe true
        }

        "runNow with a disabled agent throws UnprocessableEntityException and does not disable the prompt" {
            val f = fixture(agent = activeAgent.copy(enabled = false))
            val sp = insertPrompt(f.promptRepo)

            shouldThrow<UnprocessableEntityException> { f.trigger.runNow(sp.id) }
            f.runRepo.all().shouldBeEmpty()
            f.promptRepo.findById(sp.id)!!.enabled shouldBe true
        }

        "runNow while a run is in progress throws ConflictException" {
            val f = fixture()
            val sp = insertPrompt(f.promptRepo)
            f.runRepo.insert(
                ScheduledPromptRun(
                    scheduledPromptId = sp.id,
                    scheduledFor = nowInstant.minusSeconds(600),
                    status = RunStatus.RUNNING,
                    correlationId = "active",
                ),
            )

            shouldThrow<ConflictException> { f.trigger.runNow(sp.id) }
            f.runRepo.all() shouldHaveSize 1
        }

        "runNow twice within the same second throws ConflictException on the second call" {
            val f = fixture(targetUsers = 0)
            val sp = insertPrompt(f.promptRepo)
            // First run ends DONE (no target user) so hasActive is false; the same-instant slot is a duplicate.
            f.trigger.runNow(sp.id)

            shouldThrow<ConflictException> { f.trigger.runNow(sp.id) }
        }

        "runNow marks the run FAILED and rethrows when materialisation fails" {
            val f = fixture(failingMaterialize = true)
            val sp = insertPrompt(f.promptRepo)

            shouldThrow<IllegalStateException> { f.trigger.runNow(sp.id) }

            val run = f.runRepo.all().single()
            run.status shouldBe RunStatus.FAILED
            run.error shouldBe "boom"
        }
    }
}
