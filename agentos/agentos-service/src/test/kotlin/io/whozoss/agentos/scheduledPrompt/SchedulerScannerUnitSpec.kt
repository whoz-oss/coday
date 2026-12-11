package io.whozoss.agentos.scheduledPrompt

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.prompt.PromptService
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerEndType
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerUnit
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.UserService
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Unit tests for [SchedulerScanner].
 *
 * Uses in-memory repositories and a fixed clock — no Spring context, no Neo4j.
 *
 * A real [ScheduledPromptExecutor] is used (not a mock) so that the RUNNING/DONE transition
 * happens inside [ScheduledPromptExecutor.materialize], exactly as it does in production.
 * The [scanner] factory uses an empty user provider (0 UserRuns created), so materialize
 * transitions Runs directly to DONE. Tests that need RUNNING Runs use [scannerWithUserRunRepo]
 * with a non-empty target user set.
 * Services that are not exercised by Phase A
 * (Phase B: [PromptService], [CaseService], [PermissionService], [UserService]) are
 * relaxed mocks.
 *
 * Fixed "now": 2026-01-01 09:00:00 UTC (Thursday).
 */
class SchedulerScannerUnitSpec : StringSpec() {
    private val nowInstant = Instant.parse("2026-01-01T09:00:00Z")
    private val clock = Clock.fixed(nowInstant, ZoneOffset.UTC)
    private val today = LocalDate.of(2026, 1, 1)
    private val defaultTime = LocalTime.of(8, 0) // 08:00 UTC — before now
    private val objectMapper = jacksonObjectMapper()
    private val properties = SchedulerProperties()

    private val agentId: UUID = UUID.randomUUID()
    private val promptId: UUID = UUID.randomUUID()

    private val activeAgent =
        AgentConfig(
            metadata = EntityMetadata(id = agentId, version = 0L),
            namespaceId = null,
            name = "test-agent",
            enabled = true,
        )

    /** Default AgentConfigService mock: agent exists and is enabled. */
    private fun defaultAgentConfigService(): AgentConfigService =
        mockk<AgentConfigService>().also {
            every { it.findById(agentId) } returns activeAgent
        }

    private fun makeScheduledPromptRepo() = InMemoryScheduledPromptRepository()

    private fun makeRunRepo() = InMemoryScheduledPromptRunRepository()

    private fun scanner(
        scheduledPromptRepo: InMemoryScheduledPromptRepository,
        runRepo: InMemoryScheduledPromptRunRepository,
        agentConfigService: AgentConfigService = defaultAgentConfigService(),
        scannerProperties: SchedulerProperties = properties,
    ): SchedulerScanner {
        val userRunRepo = InMemoryScheduledPromptUserRunRepository()
        runRepo.userRunRepository = userRunRepo
        val executor =
            ScheduledPromptExecutor(
                scheduledPromptRepository = scheduledPromptRepo,
                runRepository = runRepo,
                userRunRepository = userRunRepo,
                promptService = mockk(relaxed = true),
                agentConfigService = mockk(relaxed = true),
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = mockk(relaxed = true),
                userSessionContextResolver = UserSessionContextResolver(),
                objectMapper = objectMapper,
            properties = scannerProperties,
            clock = clock,
            caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
        )
        return SchedulerScanner(
            scheduledPromptRepository = scheduledPromptRepo,
            runRepository = runRepo,
            userRunRepository = userRunRepo,
            agentConfigService = agentConfigService,
            properties = scannerProperties,
            clock = clock,
            nextRunCalculatorService = NextRunCalculatorService(clock = clock),
            executor = executor,
            executionWindowService = ExecutionWindowService(scannerProperties),
        )
    }

    /**
     * Builds a [SchedulerScanner] backed by an [InMemoryScheduledPromptUserRunRepository]
     * that resolves target users via [targetUserIdsProvider]. Returns both so tests can
     * seed UserRuns directly.
     */
    private fun scannerWithUserRunRepo(
        scheduledPromptRepo: InMemoryScheduledPromptRepository,
        runRepo: InMemoryScheduledPromptRunRepository,
        targetUserIdsProvider: (agentConfigId: UUID, namespaceId: UUID) -> Set<UUID>,
        agentConfigService: AgentConfigService = defaultAgentConfigService(),
    ): Pair<SchedulerScanner, InMemoryScheduledPromptUserRunRepository> {
        val userRunRepo = InMemoryScheduledPromptUserRunRepository(targetUserIdsProvider)
        runRepo.userRunRepository = userRunRepo
        val executor =
            ScheduledPromptExecutor(
                scheduledPromptRepository = scheduledPromptRepo,
                runRepository = runRepo,
                userRunRepository = userRunRepo,
                promptService = mockk(relaxed = true),
                agentConfigService = mockk(relaxed = true),
                caseService = mockk(relaxed = true),
                objectMapper = objectMapper,permissionService = mockk(relaxed = true),
            userService = mockk(relaxed = true),
            userSessionContextResolver = UserSessionContextResolver(),
            properties = properties,
            clock = clock,
            caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
        )
        val scanner = SchedulerScanner(
            scheduledPromptRepository = scheduledPromptRepo,
            runRepository = runRepo,
            userRunRepository = userRunRepo,
            agentConfigService = agentConfigService,
            properties = properties,
            clock = clock,
            nextRunCalculatorService = NextRunCalculatorService(clock = clock),
            executor = executor,
            executionWindowService = ExecutionWindowService(properties),
        )
        return scanner to userRunRepo
    }

    private val defaultNamespaceId: UUID = UUID.randomUUID()

    private fun InMemoryScheduledPromptRepository.insertScheduledPrompt(
        nextRunAt: Instant,
        enabled: Boolean = true,
        startDate: LocalDate = today,
        timeUtc: LocalTime = defaultTime,
        endType: SchedulerEndType = SchedulerEndType.NEVER,
        endDate: LocalDate? = null,
        maxOccurrenceCount: Int? = null,
        namespaceId: UUID? = defaultNamespaceId,
        unit: SchedulerUnit = SchedulerUnit.WEEK,
        interval: Int = 1,
    ): ScheduledPrompt {
        val scheduledPrompt =
            ScheduledPrompt(
                metadata = EntityMetadata(id = UUID.randomUUID()),
                namespaceId = namespaceId,
                agentConfigId = agentId,
                promptTemplateId = promptId,
                name = "sp-${UUID.randomUUID().toString().take(6)}",
                recurrence = Recurrence(unit = unit, interval = interval, timeUtc = timeUtc),
                planning =
                    Planning(
                        startDate = startDate,
                        endType = endType,
                        endDate = endDate,
                        maxOccurrenceCount = maxOccurrenceCount,
                    ),
                enabled = enabled,
                nextRunAt = nextRunAt,
            )
        return save(scheduledPrompt)
    }

    init {
        // -------------------------------------------------------------------------
        // Tick — no due prompts
        // -------------------------------------------------------------------------

        "tickClaim with no due prompts: no runs created" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T10:00:00Z"))
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            runRepo.all().shouldBeEmpty()
        }

        "tickClaim with disabled prompt: no runs created" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T08:00:00Z"), enabled = false)
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            runRepo.all().shouldBeEmpty()
        }

        // -------------------------------------------------------------------------
        // Tick — one due prompt, happy path
        // -------------------------------------------------------------------------

        "tickClaim with 1 due prompt: run inserted and transitioned to DONE (no target users)" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            // scanner() uses an empty user provider — 0 UserRuns created — materialize transitions to DONE
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            val runs = runRepo.all()
            runs shouldHaveSize 1
            runs.first().status shouldBe RunStatus.DONE
        }

        "tickClaim with a LOOP agent reaching several users: materialize refuses it and the run is FAILED with the reason" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            // no flowConfiguration: the loop agent runs its own loopConfig, once per user it reaches
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T08:00:00Z"))
            val loopAgentService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns activeAgent.copy(executionMode = ExecutionMode.LOOP)
                }
            val (sc, _) =
                scannerWithUserRunRepo(
                    scheduledPromptRepo,
                    runRepo,
                    targetUserIdsProvider = { _, _ -> setOf(UUID.randomUUID(), UUID.randomUUID()) },
                    agentConfigService = loopAgentService,
                )

            sc.tickClaim()

            val run = runRepo.all().single()
            run.status shouldBe RunStatus.FAILED
            run.error!! shouldContain "reaches 2 users"
        }

        "tickClaim with 1 due prompt: nextRunAt advanced" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T09:00:00Z")
            // startDate=2026-01-01 (Thursday), WEEK no filter → next slot = next Thursday 2026-01-08
            val scheduledPrompt = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot, timeUtc = LocalTime.of(9, 0))
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            val updated = scheduledPromptRepo.findById(scheduledPrompt.id)!!
            updated.nextRunAt shouldBe Instant.parse("2026-01-08T09:00:00Z")
        }

        "tickClaim with 1 due prompt: run scheduled for the claimed slot" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val scheduledPrompt = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            val run = runRepo.all().first()
            run.scheduledPromptId shouldBe scheduledPrompt.id
            run.scheduledFor shouldBe slot
        }

        // -------------------------------------------------------------------------
        // Tick — overlap (active run already exists)
        // -------------------------------------------------------------------------

        "tickClaim with active run already exists: run SKIPPED (overlap)" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val scheduledPrompt = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            runRepo.insert(
                ScheduledPromptRun(
                    scheduledPromptId = scheduledPrompt.id,
                    scheduledFor = slot.minusSeconds(3600),
                    status = RunStatus.CLAIMED,
                    correlationId = "pre-existing",
                ),
            )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            val runs = runRepo.all()
            runs shouldHaveSize 2
            runs.filter { it.correlationId != "pre-existing" }.first().status shouldBe RunStatus.SKIPPED
        }

        "tickClaim with RUNNING run already exists: run SKIPPED (overlap)" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val scheduledPrompt = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            val targetUserId = UUID.randomUUID()
            // Use scannerWithUserRunRepo so the RUNNING run has an active PENDING UserRun —
            // the settled-running sweep must NOT close it, preserving the overlap guard.
            val (scanner, userRunRepo) =
                scannerWithUserRunRepo(
                    scheduledPromptRepo,
                    runRepo,
                    targetUserIdsProvider = { _, _ -> setOf(targetUserId) },
                )
            val existingRun =
                runRepo.insert(
                    ScheduledPromptRun(
                        scheduledPromptId = scheduledPrompt.id,
                        scheduledFor = slot.minusSeconds(3600),
                        status = RunStatus.RUNNING,
                        correlationId = "running",
                    ),
                )
            // Seed a PENDING UserRun so the sweep sees a non-terminal UserRun and skips it.
            userRunRepo.materialize(existingRun.id, scheduledPrompt.agentConfigId, scheduledPrompt.namespaceId!!)

            scanner.tickClaim()

            // Existing run untouched — still has a PENDING UserRun, not settled.
            runRepo.findById(existingRun.id)!!.status shouldBe RunStatus.RUNNING
            // New run for the due slot is SKIPPED because hasActive() returned true.
            runRepo
                .all()
                .filter { it.correlationId != "running" }
                .first()
                .status shouldBe RunStatus.SKIPPED
        }

        "tickClaim with DONE run: new run inserted and transitioned to DONE (DONE is not active)" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val scheduledPrompt = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            runRepo.insert(
                ScheduledPromptRun(
                    scheduledPromptId = scheduledPrompt.id,
                    scheduledFor = slot.minusSeconds(3600),
                    status = RunStatus.DONE,
                    correlationId = "done-run",
                ),
            )
            // DONE is not active — hasActive() returns false — new run is CLAIMED then materialised to DONE
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            runRepo
                .all()
                .filter { it.correlationId != "done-run" }
                .first()
                .status shouldBe RunStatus.DONE
        }

        // -------------------------------------------------------------------------
        // Tick — DuplicateRunException (concurrent tick wins the race)
        // -------------------------------------------------------------------------

        "tickClaim with DuplicateRunException: nextRunAt still advanced" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            // startDate=2026-01-01 (Thursday), WEEK no filter → next slot = next Thursday 2026-01-08
            val scheduledPrompt = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            runRepo.insert(
                ScheduledPromptRun(
                    scheduledPromptId = scheduledPrompt.id,
                    scheduledFor = slot,
                    status = RunStatus.CLAIMED,
                    correlationId = "first-tick",
                ),
            )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            val updated = scheduledPromptRepo.findById(scheduledPrompt.id)!!
            updated.nextRunAt shouldBe Instant.parse("2026-01-08T08:00:00Z")
        }

        "tickClaim with DuplicateRunException: no extra run inserted" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val scheduledPrompt = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            runRepo.insert(
                ScheduledPromptRun(
                    scheduledPromptId = scheduledPrompt.id,
                    scheduledFor = slot,
                    status = RunStatus.CLAIMED,
                    correlationId = "first-tick",
                ),
            )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            runRepo.all() shouldHaveSize 1
        }

        // -------------------------------------------------------------------------
        // CAS advance
        // -------------------------------------------------------------------------

        "advanceNextRunAt CAS: returns true when slot matches" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val scheduledPrompt = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            scheduledPromptRepo.advanceNextRunAt(scheduledPrompt.id, slot, slot.plusSeconds(86400)).shouldBeTrue()
        }

        "advanceNextRunAt CAS: returns false when slot does not match" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val scheduledPrompt = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            scheduledPromptRepo.advanceNextRunAt(scheduledPrompt.id, slot.plusSeconds(1), slot.plusSeconds(86400)).shouldBeFalse()
        }

        // -------------------------------------------------------------------------
        // AgentConfig guard
        // -------------------------------------------------------------------------

        "tickClaim with deleted AgentConfig: ScheduledPrompt disabled, no run inserted" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val scheduledPrompt = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            val agentSvc =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns null
                }
            scanner(scheduledPromptRepo, runRepo, agentSvc).tickClaim()
            runRepo.all().shouldBeEmpty()
            scheduledPromptRepo.findById(scheduledPrompt.id)!!.enabled shouldBe false
        }

        "tickClaim with disabled AgentConfig: ScheduledPrompt disabled, no run inserted" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val scheduledPrompt = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            val agentSvc =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns activeAgent.copy(enabled = false)
                }
            scanner(scheduledPromptRepo, runRepo, agentSvc).tickClaim()
            runRepo.all().shouldBeEmpty()
            scheduledPromptRepo.findById(scheduledPrompt.id)!!.enabled shouldBe false
        }

        "tickClaim with valid AgentConfig: run inserted and transitioned to DONE (no target users)" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            scanner(scheduledPromptRepo, runRepo, defaultAgentConfigService()).tickClaim()
            runRepo.all() shouldHaveSize 1
            runRepo.all().first().status shouldBe RunStatus.DONE
        }

        // -------------------------------------------------------------------------
        // findDue
        // -------------------------------------------------------------------------

        "findDue returns only enabled prompts with nextRunAt <= now" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T08:00:00Z")) // due
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T09:00:00Z")) // due (exactly now)
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T10:00:00Z")) // not due
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T08:00:00Z"), enabled = false) // disabled
            scheduledPromptRepo.findDue(nowInstant) shouldHaveSize 2
        }

        "findDue returns all due prompts without limit" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            repeat(15) { scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T08:00:00Z")) }
            scheduledPromptRepo.findDue(nowInstant) shouldHaveSize 15
        }

        "findDue returns empty when no prompts are due" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T10:00:00Z"))
            scheduledPromptRepo.findDue(nowInstant).shouldBeEmpty()
        }

        // -------------------------------------------------------------------------
        // End condition — pre-check (before execution)
        // -------------------------------------------------------------------------

        "tickClaim with ON_DATE already past: disables without executing (slot past endDate)" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            // endDate = 2025-12-25 (in the past), slot = 2026-01-01T08:00 (due, but past endDate)
            val sp =
                scheduledPromptRepo.insertScheduledPrompt(
                    nextRunAt = Instant.parse("2026-01-01T08:00:00Z"),
                    endType = SchedulerEndType.ON_DATE,
                    endDate = LocalDate.of(2025, 12, 25),
                )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            runRepo.all().shouldBeEmpty()
            scheduledPromptRepo.findById(sp.id)!!.enabled shouldBe false
        }

        "tickClaim with OCCURRENCES already reached: disables without inserting a run" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val sp =
                scheduledPromptRepo.insertScheduledPrompt(
                    nextRunAt = slot,
                    endType = SchedulerEndType.OCCURRENCES,
                    maxOccurrenceCount = 1,
                )
            // Pre-insert 1 completed run within the planning window (startDate = 2026-01-01)
            // → already at max
            runRepo.insert(
                ScheduledPromptRun(
                    scheduledPromptId = sp.id,
                    scheduledFor = Instant.parse("2026-01-01T07:00:00Z"),
                    status = RunStatus.DONE,
                    correlationId = "prev-done",
                ),
            )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            // Only the pre-existing run, no new one inserted
            runRepo.all() shouldHaveSize 1
            scheduledPromptRepo.findById(sp.id)!!.enabled shouldBe false
        }

        // -------------------------------------------------------------------------
        // End condition — ON_DATE (post-advance)
        // -------------------------------------------------------------------------

        "tickClaim with ON_DATE: disables when next slot is after endDate" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            // endDate = 2026-01-05 → next slot after claim = 2026-01-08 > endDate
            val sp =
                scheduledPromptRepo.insertScheduledPrompt(
                    nextRunAt = slot,
                    endType = SchedulerEndType.ON_DATE,
                    endDate = LocalDate.of(2026, 1, 5),
                )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            runRepo.all() shouldHaveSize 1
            runRepo.all().first().status shouldBe RunStatus.DONE
            scheduledPromptRepo.findById(sp.id)!!.enabled shouldBe false
        }

        "tickClaim with ON_DATE: does NOT disable when next slot is before endDate" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            // endDate = 2026-01-15 → next slot = 2026-01-08 < endDate → still active
            val sp =
                scheduledPromptRepo.insertScheduledPrompt(
                    nextRunAt = slot,
                    endType = SchedulerEndType.ON_DATE,
                    endDate = LocalDate.of(2026, 1, 15),
                )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            scheduledPromptRepo.findById(sp.id)!!.enabled shouldBe true
        }

        "tickClaim with ON_DATE: last valid run is the day before endDate (exclusive at midnight)" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            // endDate = 2026-01-08 (exclusive) → endInstant = 2026-01-08T00:00Z
            // current slot Jan 1 08:00 < Jan 8 00:00 → runs
            // next slot Jan 8 08:00 >= Jan 8 00:00 → !isBefore → disables after
            val sp =
                scheduledPromptRepo.insertScheduledPrompt(
                    nextRunAt = slot,
                    endType = SchedulerEndType.ON_DATE,
                    endDate = LocalDate.of(2026, 1, 8),
                )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            runRepo.all() shouldHaveSize 1
            runRepo.all().first().status shouldBe RunStatus.DONE
            scheduledPromptRepo.findById(sp.id)!!.enabled shouldBe false
        }

        // -------------------------------------------------------------------------
        // End condition — OCCURRENCES
        // -------------------------------------------------------------------------

        "tickClaim with OCCURRENCES: disables when completed runs reach maxOccurrenceCount" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val sp =
                scheduledPromptRepo.insertScheduledPrompt(
                    nextRunAt = slot,
                    endType = SchedulerEndType.OCCURRENCES,
                    maxOccurrenceCount = 2,
                )
            // Pre-insert 1 completed run within the planning window (startDate = 2026-01-01)
            runRepo.insert(
                ScheduledPromptRun(
                    scheduledPromptId = sp.id,
                    scheduledFor = Instant.parse("2026-01-01T07:00:00Z"),
                    status = RunStatus.DONE,
                    correlationId = "prev-1",
                ),
            )
            // tickClaim inserts run #2 → total completed = 2 (prev + this one) ≥ maxOccurrenceCount = 2
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            scheduledPromptRepo.findById(sp.id)!!.enabled shouldBe false
        }

        "tickClaim with OCCURRENCES: runs before startDate do NOT count toward maxOccurrenceCount" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            // startDate = today (2026-01-01), maxOccurrenceCount = 1
            val sp =
                scheduledPromptRepo.insertScheduledPrompt(
                    nextRunAt = slot,
                    endType = SchedulerEndType.OCCURRENCES,
                    maxOccurrenceCount = 1,
                )
            // Pre-insert 1 completed run BEFORE startDate (from the old planning window)
            // This run must NOT count toward the quota
            runRepo.insert(
                ScheduledPromptRun(
                    scheduledPromptId = sp.id,
                    scheduledFor = Instant.parse("2025-12-31T08:00:00Z"), // before 2026-01-01
                    status = RunStatus.DONE,
                    correlationId = "old-window-run",
                ),
            )
            // tickClaim runs the due slot → quota count = 1 (only the new run counts)
            // → disables after (count reaches maxOccurrenceCount = 1)
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            // The new run was inserted (old-window run does not block it)
            runRepo.all().filter { it.correlationId != "old-window-run" } shouldHaveSize 1
            // After inserting run #1 in the window, count = 1 >= max = 1 → disabled
            scheduledPromptRepo.findById(sp.id)!!.enabled shouldBe false
        }

        "tickClaim with OCCURRENCES: runs before startDate do NOT block pre-check (quota not consumed)" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            // startDate = today (2026-01-01), maxOccurrenceCount = 1
            val sp =
                scheduledPromptRepo.insertScheduledPrompt(
                    nextRunAt = slot,
                    endType = SchedulerEndType.OCCURRENCES,
                    maxOccurrenceCount = 1,
                )
            // Pre-insert 2 completed runs BEFORE startDate
            // Neither should count — the pre-check must NOT disable the prompt
            runRepo.insert(
                ScheduledPromptRun(
                    scheduledPromptId = sp.id,
                    scheduledFor = Instant.parse("2025-12-30T08:00:00Z"),
                    status = RunStatus.DONE,
                    correlationId = "old-1",
                ),
            )
            runRepo.insert(
                ScheduledPromptRun(
                    scheduledPromptId = sp.id,
                    scheduledFor = Instant.parse("2025-12-31T08:00:00Z"),
                    status = RunStatus.DONE,
                    correlationId = "old-2",
                ),
            )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            // The due slot must have been executed (old-window runs did not consume the quota)
            runRepo.all().filter { it.correlationId !in listOf("old-1", "old-2") } shouldHaveSize 1
        }

        "tickClaim with OCCURRENCES: does NOT disable when completed runs are below maxOccurrenceCount" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val sp =
                scheduledPromptRepo.insertScheduledPrompt(
                    nextRunAt = slot,
                    endType = SchedulerEndType.OCCURRENCES,
                    maxOccurrenceCount = 5,
                )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            scheduledPromptRepo.findById(sp.id)!!.enabled shouldBe true
        }

        "tickClaim with OCCURRENCES: SKIPPED runs count toward maxOccurrenceCount" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val sp =
                scheduledPromptRepo.insertScheduledPrompt(
                    nextRunAt = slot,
                    endType = SchedulerEndType.OCCURRENCES,
                    maxOccurrenceCount = 2,
                )
            // Pre-insert 1 SKIPPED run within the planning window (startDate = 2026-01-01)
            // Slots count, not just successful executions
            runRepo.insert(
                ScheduledPromptRun(
                    scheduledPromptId = sp.id,
                    scheduledFor = Instant.parse("2026-01-01T07:00:00Z"),
                    status = RunStatus.SKIPPED,
                    correlationId = "skipped",
                ),
            )
            // tickClaim inserts run #2 (SKIPPED + this one) → total = 2 ≥ maxOccurrenceCount = 2 → disables
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            scheduledPromptRepo.findById(sp.id)!!.enabled shouldBe false
        }

        // -------------------------------------------------------------------------
        // Catch-up guard (#1935): missed slots are skipped, not replayed one per tick
        // -------------------------------------------------------------------------

        "tickClaim with a MINUTE prompt a day behind: one run for the claimed slot, nextRunAt jumps past now" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            // nextRunAt = a day before the fixed now (2026-01-01T09:00Z)
            val slot = Instant.parse("2025-12-31T09:00:00Z")
            val sp = scheduledPromptRepo.insertScheduledPrompt(
                nextRunAt = slot,
                startDate = LocalDate.of(2025, 12, 31),
                timeUtc = LocalTime.of(9, 0),
                unit = SchedulerUnit.MINUTE,
                interval = 1,
            )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            runRepo.all() shouldHaveSize 1
            runRepo.all().first().scheduledFor shouldBe slot
            // Without the guard this would be 2025-12-31T09:01:00Z, replaying 1 440 slots one per tick.
            scheduledPromptRepo.findById(sp.id)!!.nextRunAt shouldBe Instant.parse("2026-01-01T09:01:00Z")
        }

        "tickClaim with a MINUTE prompt on time: nextRunAt is the next slot of the period" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T09:00:00Z")
            val sp = scheduledPromptRepo.insertScheduledPrompt(
                nextRunAt = slot,
                timeUtc = LocalTime.of(8, 0),
                unit = SchedulerUnit.MINUTE,
                interval = 15,
            )
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            scheduledPromptRepo.findById(sp.id)!!.nextRunAt shouldBe Instant.parse("2026-01-01T09:15:00Z")
        }

        // -------------------------------------------------------------------------
        // Manual runs never consume the occurrence quota (#1935)
        // -------------------------------------------------------------------------

        "tickClaim with OCCURRENCES: a MANUAL run does not count toward maxOccurrenceCount" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val sp = scheduledPromptRepo.insertScheduledPrompt(
                nextRunAt = slot,
                endType = SchedulerEndType.OCCURRENCES,
                maxOccurrenceCount = 2,
            )
            runRepo.insert(ScheduledPromptRun(
                scheduledPromptId = sp.id,
                scheduledFor = Instant.parse("2026-01-01T07:00:00Z"),
                status = RunStatus.DONE,
                correlationId = "manual",
                trigger = RunTrigger.MANUAL,
            ))
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            // The slot was claimed (pre-check not reached) and the quota is 1 of 2: still enabled.
            runRepo.all().filter { it.correlationId != "manual" } shouldHaveSize 1
            scheduledPromptRepo.findById(sp.id)!!.enabled shouldBe true
        }

        "tickClaim with OCCURRENCES maxOccurrenceCount=1: a MANUAL run does not prevent the slot from being claimed" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val sp = scheduledPromptRepo.insertScheduledPrompt(
                nextRunAt = slot,
                endType = SchedulerEndType.OCCURRENCES,
                maxOccurrenceCount = 1,
            )
            runRepo.insert(ScheduledPromptRun(
                scheduledPromptId = sp.id,
                scheduledFor = Instant.parse("2026-01-01T07:00:00Z"),
                status = RunStatus.DONE,
                correlationId = "manual",
                trigger = RunTrigger.MANUAL,
            ))
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            runRepo.all().filter { it.correlationId != "manual" } shouldHaveSize 1
        }

        // -------------------------------------------------------------------------
        // Orphaned CLAIMED sweep (crash recovery)
        // -------------------------------------------------------------------------

        "tickClaim sweeps orphaned CLAIMED runs older than threshold — marks FAILED" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val sp = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T10:00:00Z")) // not due
            // Insert a CLAIMED run with creation time well in the past (orphaned)
            val orphanedRun =
                ScheduledPromptRun(
                    metadata = EntityMetadata(id = UUID.randomUUID(), created = Instant.parse("2026-01-01T08:00:00Z")),
                    scheduledPromptId = sp.id,
                    scheduledFor = Instant.parse("2026-01-01T08:00:00Z"),
                    status = RunStatus.CLAIMED,
                    correlationId = "orphaned",
                )
            runRepo.insert(orphanedRun)

            scanner(scheduledPromptRepo, runRepo).tickClaim()

            val updated = runRepo.findById(orphanedRun.id)!!
            updated.status shouldBe RunStatus.FAILED
            updated.error shouldBe "Orphaned CLAIMED — materialize never completed (crash recovery)"
        }

        "tickClaim does NOT sweep recent CLAIMED runs (within threshold)" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val sp = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T10:00:00Z")) // not due
            // Insert a CLAIMED run with creation time = now (recent, not orphaned)
            val recentRun =
                ScheduledPromptRun(
                    metadata = EntityMetadata(id = UUID.randomUUID(), created = nowInstant),
                    scheduledPromptId = sp.id,
                    scheduledFor = nowInstant,
                    status = RunStatus.CLAIMED,
                    correlationId = "recent",
                )
            runRepo.insert(recentRun)

            scanner(scheduledPromptRepo, runRepo).tickClaim()

            val updated = runRepo.findById(recentRun.id)!!
            updated.status shouldBe RunStatus.CLAIMED // not touched
        }

        "tickClaim sweep unblocks hasActive guard — next slot is CLAIMED not SKIPPED" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val sp = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            // Insert an orphaned CLAIMED run for a previous slot
            val orphanedRun =
                ScheduledPromptRun(
                    metadata = EntityMetadata(id = UUID.randomUUID(), created = Instant.parse("2025-12-31T08:00:00Z")),
                    scheduledPromptId = sp.id,
                    scheduledFor = Instant.parse("2025-12-31T08:00:00Z"),
                    status = RunStatus.CLAIMED,
                    correlationId = "orphaned",
                )
            runRepo.insert(orphanedRun)

            // Without the sweep, hasActive() would return true → SKIPPED
            // With the sweep, the orphan is marked FAILED first → hasActive() returns false → CLAIMED
            scanner(scheduledPromptRepo, runRepo).tickClaim()

            val runs = runRepo.all()
            val orphan = runs.first { it.correlationId == "orphaned" }
            orphan.status shouldBe RunStatus.FAILED

            val newRun = runs.first { it.correlationId != "orphaned" }
            newRun.status shouldBe RunStatus.DONE
        }

        // -------------------------------------------------------------------------
        // Orphaned RUNNING sweep (crash recovery)
        // -------------------------------------------------------------------------

        "tickClaim closes orphaned RUNNING run as DONE when all UserRuns are settled" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            // ScheduledPrompt not due — the RUNNING sweep must fire independently of findDue
            val sp = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T10:00:00Z"))
            val targetUserId = UUID.randomUUID()
            val (scanner, userRunRepo) =
                scannerWithUserRunRepo(
                    scheduledPromptRepo,
                    runRepo,
                    targetUserIdsProvider = { _, _ -> setOf(targetUserId) },
                )

            // Insert a RUNNING run directly (simulates a run that was materialised but whose
            // parent closure was lost in a crash)
            val run =
                ScheduledPromptRun(
                    metadata = EntityMetadata(id = UUID.randomUUID(), created = Instant.parse("2026-01-01T08:00:00Z")),
                    scheduledPromptId = sp.id,
                    scheduledFor = Instant.parse("2026-01-01T08:00:00Z"),
                    status = RunStatus.RUNNING,
                    correlationId = "orphaned-running",
                )
            runRepo.insert(run)

            // Seed a terminal UserRun (DONE) — materialize then mark terminal
            userRunRepo.materialize(run.id, sp.agentConfigId, sp.namespaceId!!)
            val ur = userRunRepo.findByRunId(run.id).first()
            userRunRepo.markTerminal(ur.id, UserRunStatus.DONE, nowInstant)

            scanner.tickClaim()

            runRepo.findById(run.id)!!.status shouldBe RunStatus.DONE
        }

        "tickClaim closes orphaned RUNNING run as FAILED when a UserRun has failed" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val sp = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T10:00:00Z"))
            val targetUserId = UUID.randomUUID()
            val (scanner, userRunRepo) =
                scannerWithUserRunRepo(
                    scheduledPromptRepo,
                    runRepo,
                    targetUserIdsProvider = { _, _ -> setOf(targetUserId) },
                )

            val run =
                ScheduledPromptRun(
                    metadata = EntityMetadata(id = UUID.randomUUID(), created = Instant.parse("2026-01-01T08:00:00Z")),
                    scheduledPromptId = sp.id,
                    scheduledFor = Instant.parse("2026-01-01T08:00:00Z"),
                    status = RunStatus.RUNNING,
                    correlationId = "orphaned-running-failed",
                )
            runRepo.insert(run)

            userRunRepo.materialize(run.id, sp.agentConfigId, sp.namespaceId!!)
            val ur = userRunRepo.findByRunId(run.id).first()
            userRunRepo.markTerminal(ur.id, UserRunStatus.FAILED, nowInstant, "boom")

            scanner.tickClaim()

            runRepo.findById(run.id)!!.status shouldBe RunStatus.FAILED
        }

        "tickClaim does NOT close RUNNING run when UserRuns are still active" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val sp = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = Instant.parse("2026-01-01T10:00:00Z"))
            val targetUserId = UUID.randomUUID()
            val (scanner, userRunRepo) =
                scannerWithUserRunRepo(
                    scheduledPromptRepo,
                    runRepo,
                    targetUserIdsProvider = { _, _ -> setOf(targetUserId) },
                )

            val run =
                ScheduledPromptRun(
                    metadata = EntityMetadata(id = UUID.randomUUID(), created = Instant.parse("2026-01-01T08:00:00Z")),
                    scheduledPromptId = sp.id,
                    scheduledFor = Instant.parse("2026-01-01T08:00:00Z"),
                    status = RunStatus.RUNNING,
                    correlationId = "still-running",
                )
            runRepo.insert(run)

            // Materialize but do NOT mark terminal — UserRun stays PENDING
            userRunRepo.materialize(run.id, sp.agentConfigId, sp.namespaceId!!)

            scanner.tickClaim()

            runRepo.findById(run.id)!!.status shouldBe RunStatus.RUNNING
        }

        // -------------------------------------------------------------------------
        // Tick isolation — one failing prompt must not block others
        // -------------------------------------------------------------------------

        "tickClaim: exception in claim() for one prompt does not block subsequent prompts" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val sp1 = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            val sp2 = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)

            // Real repo for sp2's run tracking; mock that throws on insert for sp1 only.
            val realRunRepo = makeRunRepo()
            val throwingRunRepo =
                mockk<ScheduledPromptRunRepository>(relaxed = true).also {
                    every { it.insert(match { run -> run.scheduledPromptId == sp1.id }) } throws
                        RuntimeException("Simulated Neo4j failure for sp1")
                    every { it.insert(match { run -> run.scheduledPromptId == sp2.id }) } answers {
                        realRunRepo.insert(firstArg())
                    }
                    every { it.hasActive(any()) } returns false
                    every { it.findOrphanedClaimed(any()) } returns emptyList()
                    every { it.findSettledRunning() } returns emptyList()
                    every { it.findById(any()) } answers { realRunRepo.findById(firstArg()) }
                    every { it.updateStatus(any(), any(), any(), any()) } answers {
                        realRunRepo.updateStatus(firstArg(), secondArg(), thirdArg(), arg(3))
                    }
                    every { it.countCompletedRuns(any(), any()) } returns 0
                }

            val userRunRepo = InMemoryScheduledPromptUserRunRepository()
            val executor =
                ScheduledPromptExecutor(
                    scheduledPromptRepository = scheduledPromptRepo,
                    runRepository = throwingRunRepo,
                    userRunRepository = userRunRepo,
                    promptService = mockk(relaxed = true),
                    agentConfigService = mockk(relaxed = true),
                    caseService = mockk(relaxed = true),
                    objectMapper = objectMapper,permissionService = mockk(relaxed = true),
                userService = mockk(relaxed = true),
                userSessionContextResolver = UserSessionContextResolver(),
                properties = properties,
                clock = clock,
                caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
            )
            val sc = SchedulerScanner(
                scheduledPromptRepository = scheduledPromptRepo,
                runRepository = throwingRunRepo,
                userRunRepository = userRunRepo,
                agentConfigService = defaultAgentConfigService(),
                properties = properties,
                clock = clock,
                nextRunCalculatorService = NextRunCalculatorService(clock = clock),
                executor = executor,
                executionWindowService = ExecutionWindowService(properties),
            )

            // Must not throw — sp1 fails, sp2 must still be processed
            sc.tickClaim()

            // sp2 produced a run, sp1 did not (exception on insert)
            realRunRepo.all().any { it.scheduledPromptId == sp2.id } shouldBe true
            realRunRepo.all().none { it.scheduledPromptId == sp1.id } shouldBe true
        }

        // -------------------------------------------------------------------------
        // updateEnabled does not overwrite nextRunAt
        // -------------------------------------------------------------------------

        "tickClaim with deleted AgentConfig: nextRunAt is preserved after disable" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val sp = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)

            val agentSvc =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns null
                }
            scanner(scheduledPromptRepo, runRepo, agentSvc).tickClaim()

            val updated = scheduledPromptRepo.findById(sp.id)!!
            updated.enabled shouldBe false
            // nextRunAt must be untouched — updateEnabled only writes enabled
            updated.nextRunAt shouldBe slot
        }

        "tickClaim with ON_DATE end condition: nextRunAt is preserved after post-advance disable" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            // endDate = 2026-01-05 → next slot Jan 8 > endDate → disables after advance
            val sp =
                scheduledPromptRepo.insertScheduledPrompt(
                    nextRunAt = slot,
                    endType = SchedulerEndType.ON_DATE,
                    endDate = LocalDate.of(2026, 1, 5),
                )
            scanner(scheduledPromptRepo, runRepo).tickClaim()

            val updated = scheduledPromptRepo.findById(sp.id)!!
            updated.enabled shouldBe false
            // nextRunAt must have been advanced to Jan 8, not reverted to the original slot
            updated.nextRunAt shouldBe Instant.parse("2026-01-08T08:00:00Z")
        }

        // -------------------------------------------------------------------------
        // Startup invariant: leaseMinutes > launchTimeoutSeconds
        // -------------------------------------------------------------------------

        "SchedulerScanner startup: throws when leaseMinutes * 60 <= launchTimeoutSeconds" {
            val badProperties =
                SchedulerProperties(
                    leaseMinutes = 1L, // 60 seconds
                    launchTimeoutSeconds = 60L, // equal → not strictly greater
                )
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val userRunRepo = InMemoryScheduledPromptUserRunRepository()
            val executor =
                ScheduledPromptExecutor(
                    scheduledPromptRepository = scheduledPromptRepo,
                    runRepository = runRepo,
                    userRunRepository = userRunRepo,
                    promptService = mockk(relaxed = true),
                    agentConfigService = mockk(relaxed = true),
                    caseService = mockk(relaxed = true),
                    objectMapper = objectMapper,permissionService = mockk(relaxed = true),
                userService = mockk(relaxed = true),
                userSessionContextResolver = UserSessionContextResolver(),
                properties = badProperties,
                clock = clock,
                caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
            )
            val sc = SchedulerScanner(
                scheduledPromptRepository = scheduledPromptRepo,
                runRepository = runRepo,
                userRunRepository = userRunRepo,
                agentConfigService = defaultAgentConfigService(),
                properties = badProperties,
                clock = clock,
                nextRunCalculatorService = NextRunCalculatorService(clock = clock),
                executor = executor,
                executionWindowService = ExecutionWindowService(badProperties),
            )
            io.kotest.assertions.throwables.shouldThrow<IllegalArgumentException> {
                sc.logStartup()
            }
        }

        // -------------------------------------------------------------------------
        // Pause guards — tickClaim
        // -------------------------------------------------------------------------

        "tickClaim when paused: no runs created" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            val sc = scanner(scheduledPromptRepo, runRepo)
            sc.pauseClaim()
            sc.tickClaim()
            runRepo.all().shouldBeEmpty()
        }

        "tickClaim when resumed after pause: runs created normally" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            val sc = scanner(scheduledPromptRepo, runRepo)
            sc.pauseClaim()
            sc.tickClaim()
            runRepo.all().shouldBeEmpty()
            sc.resumeClaim()
            sc.tickClaim()
            runRepo.all() shouldHaveSize 1
        }

        // -------------------------------------------------------------------------
        // Startup invariant: leaseMinutes > launchTimeoutSeconds (valid case)
        // -------------------------------------------------------------------------

        "SchedulerScanner startup: does not throw when leaseMinutes * 60 > launchTimeoutSeconds" {
            val goodProperties =
                SchedulerProperties(
                    leaseMinutes = 2L, // 120 seconds
                    launchTimeoutSeconds = 60L, // strictly less → valid
                )
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val userRunRepo = InMemoryScheduledPromptUserRunRepository()
            val executor =
                ScheduledPromptExecutor(
                    scheduledPromptRepository = scheduledPromptRepo,
                    runRepository = runRepo,
                    userRunRepository = userRunRepo,
                    promptService = mockk(relaxed = true),
                    agentConfigService = mockk(relaxed = true),
                    caseService = mockk(relaxed = true),
                    objectMapper = objectMapper,permissionService = mockk(relaxed = true),
                userService = mockk(relaxed = true),
                userSessionContextResolver = UserSessionContextResolver(),
                properties = goodProperties,
                clock = clock,
                caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
            )
            val sc = SchedulerScanner(
                scheduledPromptRepository = scheduledPromptRepo,
                runRepository = runRepo,
                userRunRepository = userRunRepo,
                agentConfigService = defaultAgentConfigService(),
                properties = goodProperties,
                clock = clock,
                nextRunCalculatorService = NextRunCalculatorService(clock = clock),
                executor = executor,
                executionWindowService = ExecutionWindowService(goodProperties),
            )
            // Must not throw
            sc.logStartup()
        }

        // -------------------------------------------------------------------------
        // End condition — NEVER
        // -------------------------------------------------------------------------

        "tickClaim with NEVER: does not disable regardless of run count" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val sp = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            repeat(10) { i ->
                runRepo.insert(
                    ScheduledPromptRun(
                        scheduledPromptId = sp.id,
                        scheduledFor = slot.minusSeconds((i + 1) * 86400L),
                        status = RunStatus.DONE,
                        correlationId = "done-$i",
                    ),
                )
            }
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            scheduledPromptRepo.findById(sp.id)!!.enabled shouldBe true
        }

        // -------------------------------------------------------------------------
        // Execution window guard (offpeak exclusion)
        // -------------------------------------------------------------------------

        "tickClaim outside execution window: no runs created" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z") // due
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            // nowInstant = 2026-01-01T09:00:00Z (Thursday)
            // Window: FRIDAY 22:00 → MONDAY 05:00 (weekend only) — Thursday 09:00 is outside
            scanner(
                scheduledPromptRepo,
                runRepo,
                scannerProperties = SchedulerProperties(windows = listOf("FRIDAY 22:00", "MONDAY 05:00")),
            ).tickClaim()
            runRepo.all().shouldBeEmpty()
        }

        "tickClaim inside execution window: runs created normally" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z") // due
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            // nowInstant = 2026-01-01T09:00:00Z (Thursday)
            // Window: MONDAY 00:00 → FRIDAY 22:00 — Thursday 09:00 is inside
            scanner(
                scheduledPromptRepo,
                runRepo,
                scannerProperties = SchedulerProperties(windows = listOf("MONDAY 00:00", "FRIDAY 22:00")),
            ).tickClaim()
            runRepo.all() shouldHaveSize 1
        }

        "tickClaim outside window: nextRunAt is NOT advanced (prompts accumulate)" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            val sp = scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            // Thursday 09:00 is outside the weekend-only window
            scanner(
                scheduledPromptRepo,
                runRepo,
                scannerProperties = SchedulerProperties(windows = listOf("FRIDAY 22:00", "MONDAY 05:00")),
            ).tickClaim()
            // nextRunAt must be unchanged — the slot must accumulate until the window opens
            scheduledPromptRepo.findById(sp.id)!!.nextRunAt shouldBe slot
        }

        "tickClaim pause takes precedence over window check" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            // Thursday 09:00 is inside this window — but pause takes precedence
            val sc =
                scanner(
                    scheduledPromptRepo,
                    runRepo,
                    scannerProperties = SchedulerProperties(windows = listOf("MONDAY 00:00", "FRIDAY 22:00")),
                )
            sc.pauseClaim()
            sc.tickClaim()
            runRepo.all().shouldBeEmpty()
        }

        "tickClaim no windows configured: runs created regardless of time" {
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val slot = Instant.parse("2026-01-01T08:00:00Z")
            scheduledPromptRepo.insertScheduledPrompt(nextRunAt = slot)
            // Default SchedulerProperties has windows = emptyList() → always-open
            scanner(scheduledPromptRepo, runRepo).tickClaim()
            runRepo.all() shouldHaveSize 1
        }

        // -------------------------------------------------------------------------
        // Watchdog
        // -------------------------------------------------------------------------

        "tickWatchdog: executor running → no restart" {
            // Build a scanner with a mocked executor that reports isRunning() = true
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val userRunRepo = InMemoryScheduledPromptUserRunRepository()
            val mockExecutor =
                mockk<ScheduledPromptExecutor>(relaxed = true).also {
                    every { it.isRunning() } returns true
                }
            val sc =
                SchedulerScanner(
                    scheduledPromptRepository = scheduledPromptRepo,
                    runRepository = runRepo,
                    userRunRepository = userRunRepo,
                    agentConfigService = defaultAgentConfigService(),
                    properties = properties,
                    clock = clock,
                    nextRunCalculatorService = NextRunCalculatorService(clock = clock),
                    executor = mockExecutor,
                    executionWindowService = ExecutionWindowService(properties),
                )

            sc.tickWatchdog()

            verify(exactly = 0) { mockExecutor.restart() }
        }

        "tickWatchdog: executor dead → restart called" {
            // Build a scanner with a mocked executor that reports isRunning() = false
            val scheduledPromptRepo = makeScheduledPromptRepo()
            val runRepo = makeRunRepo()
            val userRunRepo = InMemoryScheduledPromptUserRunRepository()
            val mockExecutor =
                mockk<ScheduledPromptExecutor>(relaxed = true).also {
                    every { it.isRunning() } returns false
                }
            val sc =
                SchedulerScanner(
                    scheduledPromptRepository = scheduledPromptRepo,
                    runRepository = runRepo,
                    userRunRepository = userRunRepo,
                    agentConfigService = defaultAgentConfigService(),
                    properties = properties,
                    clock = clock,
                    nextRunCalculatorService = NextRunCalculatorService(clock = clock),
                    executor = mockExecutor,
                    executionWindowService = ExecutionWindowService(properties),
                )

            sc.tickWatchdog()

            verify(exactly = 1) { mockExecutor.restart() }
        }
    }
}
