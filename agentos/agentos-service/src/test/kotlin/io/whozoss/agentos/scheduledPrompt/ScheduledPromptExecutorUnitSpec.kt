package io.whozoss.agentos.scheduledPrompt

import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.data.forAll
import io.kotest.data.row
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRuntime
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.prompt.Prompt
import io.whozoss.agentos.prompt.PromptService
import io.whozoss.agentos.prompt.PromptTranslation
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerEndType
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerUnit
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextProvider
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Unit tests for [ScheduledPromptExecutor].
 *
 * Uses in-memory repositories and MockK stubs — no Spring context, no Neo4j.
 *
 * Fixed clock: 2026-01-01 09:00:00 UTC.
 *
 * Phase B tests call [ScheduledPromptExecutor.processUserRun] directly (`internal`)
 * rather than starting the full lifecycle loop. This keeps the tests fast and
 * deterministic without coroutine infrastructure.
 *
 * The [InMemoryScheduledPromptUserRunRepository] is constructed with a [targetUserIdsProvider]
 * lambda to simulate the Neo4j deployment-graph traversal without touching a database.
 *
 * The executor always creates its Case through the two-argument `CaseService.create(case, worktree)` with
 * an explicit Boolean (#1862), so every stub below targets that overload.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ScheduledPromptExecutorUnitSpec : StringSpec() {
    private val nowInstant = Instant.parse("2026-01-01T09:00:00Z")
    private val clock = Clock.fixed(nowInstant, ZoneOffset.UTC)

    private val namespaceId: UUID = UUID.fromString("10000000-0000-0000-0000-000000000001")
    private val agentId: UUID = UUID.fromString("20000000-0000-0000-0000-000000000001")
    private val promptTemplateId: UUID = UUID.fromString("30000000-0000-0000-0000-000000000001")
    private val userId1: UUID = UUID.fromString("40000000-0000-0000-0000-000000000001")
    private val userId2: UUID = UUID.fromString("40000000-0000-0000-0000-000000000002")
    private val caseId: UUID = UUID.fromString("50000000-0000-0000-0000-000000000001")

    private val properties =
        SchedulerProperties(
            batchSize = 5,
            leaseMinutes = 30L,
        )

    private val user1 =
        User(
            metadata = EntityMetadata(id = userId1),
            externalId = "user1@example.com",
            firstname = "Alice",
            lastname = "Smith",
        )
    private val user2 =
        User(
            metadata = EntityMetadata(id = userId2),
            externalId = "user2@example.com",
            firstname = "Bob",
            lastname = "Jones",
        )

    private val objectMapper = jacksonObjectMapper()

    private fun makeScheduledPrompt(nsId: UUID? = namespaceId, worktree: Boolean = false) =
        ScheduledPrompt(
            metadata = EntityMetadata(id = UUID.randomUUID()),
            namespaceId = nsId,
            agentConfigId = agentId,
            promptTemplateId = promptTemplateId,
            name = "Weekly Digest",
            recurrence = Recurrence(unit = SchedulerUnit.WEEK, timeUtc = LocalTime.of(9, 0)),
            planning = Planning(startDate = LocalDate.of(2026, 1, 1), endType = SchedulerEndType.NEVER),
        worktree = worktree,
            nextRunAt = nowInstant,
        )

    private fun makeRun(sp: ScheduledPrompt) =
        ScheduledPromptRun(
            metadata = EntityMetadata(id = UUID.randomUUID()),
            scheduledPromptId = sp.id,
            scheduledFor = nowInstant,
            status = RunStatus.CLAIMED,
            correlationId = "test-run",
        )

    private fun makePromptTemplate(content: String = "Run your weekly digest report.") =
        Prompt(
            metadata = EntityMetadata(id = promptTemplateId),
            name = "digest-template",
            content = listOf(content),
        )

    private fun makeAgentConfig(name: String = "weekly-agent") =
        AgentConfig(
            metadata = EntityMetadata(id = agentId),
            namespaceId = namespaceId,
            name = name,
        )

    /** Stubs deployed access via the same query used by the interactive @mention flow. */
    private fun AgentConfigService.stubDeployedAccess(agentName: String = "weekly-agent") {
        every {
            findDeployedByNamespaceIdAndUserIdAndName(
                namespaceId = namespaceId,
                userId = userId1,
                agentName = agentName,
            )
        } returns listOf(makeAgentConfig(agentName))
    }

    /** Stubs no deployed access — user has lost access to the agent. */
    private fun AgentConfigService.stubNoDeployedAccess(agentName: String = "weekly-agent") {
        every {
            findDeployedByNamespaceIdAndUserIdAndName(
                namespaceId = namespaceId,
                userId = userId1,
                agentName = agentName,
            )
        } returns emptyList()
    }

    private fun makeIdleRuntime(): CaseRuntime {
        val rt = mockk<CaseRuntime>(relaxed = true)
        every { rt.statusFlow } returns MutableStateFlow(CaseStatus.IDLE)
        every { rt.isRunning() } returns false
        return rt
    }

    private fun makeSpRepo(sp: ScheduledPrompt): ScheduledPromptRepository {
        val repo = mockk<ScheduledPromptRepository>()
        every { repo.findByIds(listOf(sp.id)) } returns listOf(sp)
        return repo
    }

    /**
     * Build an [InMemoryScheduledPromptUserRunRepository] whose graph-traversal materialize
     * returns [targetUserIds] for any `(agentConfigId, namespaceId)` pair.
     */
    private fun makeUserRunRepo(targetUserIds: Set<UUID> = emptySet()) = InMemoryScheduledPromptUserRunRepository { _, _ -> targetUserIds }

    private fun executor(
        spRepo: ScheduledPromptRepository,
        runRepo: ScheduledPromptRunRepository,
        userRunRepo: ScheduledPromptUserRunRepository,
        promptService: PromptService,
        agentConfigService: AgentConfigService = mockk(relaxed = true),
        caseService: CaseService,
        permissionService: PermissionService,
        userService: UserService,
        userSessionContextResolver: UserSessionContextResolver = UserSessionContextResolver(),
    ) = ScheduledPromptExecutor(
        scheduledPromptRepository = spRepo,
        runRepository = runRepo,
        userRunRepository = userRunRepo,
        userService = userService,
        promptService = promptService,
        agentConfigService = agentConfigService,
        permissionService = permissionService,
        userSessionContextResolver = userSessionContextResolver,
        caseService = caseService,
        objectMapper = objectMapper,
        properties = properties,
        clock = clock,
        caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
    )

    /** Runs one UserRun of [sp] against [caseService] and returns that UserRun as stored afterwards. */
    private suspend fun processOneUserRun(
        sp: ScheduledPrompt,
        caseService: CaseService,
        permissionService: PermissionService = mockk(relaxed = true),
    ): ScheduledPromptUserRun {
        val run = makeRun(sp).copy(status = RunStatus.RUNNING)
        val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
        val userRunRepo = makeUserRunRepo(setOf(userId1)).also {
            it.materialize(run.id, agentId, namespaceId)
        }
        val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()
        val promptService = mockk<PromptService>().also {
            every { it.findById(promptTemplateId) } returns makePromptTemplate()
        }
        val agentConfigService = mockk<AgentConfigService>().also {
            every { it.findById(agentId) } returns makeAgentConfig()
            it.stubDeployedAccess()
        }
        val userService = mockk<UserService>().also {
            every { it.findById(userId1) } returns user1
        }
        executor(
            spRepo = makeSpRepo(sp),
            runRepo = runRepo,
            userRunRepo = userRunRepo,
            promptService = promptService,
            agentConfigService = agentConfigService,
            caseService = caseService,
            permissionService = permissionService,
            userService = userService,
        ).processUserRun(userRun)
        return userRunRepo.all().first { it.id == userRun.id }
    }

    private fun idleCaseService(): CaseService {
        val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
        return mockk<CaseService>(relaxed = true).also {
            every { it.create(any(), any()) } returns createdCase
            every { it.findActiveRuntime(caseId) } returns null
            every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
        }
    }

    init {

        // -------------------------------------------------------------------------
        // Phase A — Materialisation
        // -------------------------------------------------------------------------

        "Phase A: a LOOP agent reaching several users is refused before the Run moves on, whatever its payload source" {
            forAll(
                row(ExecutionMode.LOOP, setOf(userId1, userId2), RunStatus.CLAIMED),
                row(ExecutionMode.LOOP, setOf(userId1), RunStatus.RUNNING),
                row(ExecutionMode.SIMPLE, setOf(userId1, userId2), RunStatus.RUNNING),
            ) { mode, targets, expectedStatus ->
                // no flowConfiguration: a LOOP agent then runs its own loopConfig, once per user it reaches
                val sp = makeScheduledPrompt()
                val run = makeRun(sp)
                val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
                val exec =
                    executor(
                        spRepo = makeSpRepo(sp),
                        runRepo = runRepo,
                        userRunRepo = makeUserRunRepo(targets),
                        promptService = mockk(relaxed = true),
                        caseService = mockk(relaxed = true),
                        permissionService = mockk(relaxed = true),
                        userService = mockk(relaxed = true),
                    )
                val agentConfig = makeAgentConfig().copy(executionMode = mode)

                if (expectedStatus == RunStatus.CLAIMED) {
                    shouldThrow<IllegalStateException> { exec.materialize(run, sp, agentConfig) }.message.orEmpty().also {
                        it shouldContain "reaches ${targets.size} users"
                        it shouldContain "single user"
                    }
                } else {
                    exec.materialize(run, sp, agentConfig)
                }

                runRepo.findById(run.id)!!.status shouldBe expectedStatus
            }
        }

        "Phase A: materialise creates PENDING UserRuns for each target user" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo = makeUserRunRepo(setOf(userId1, userId2))

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = mockk(relaxed = true),
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = mockk(relaxed = true),
            ).materialize(run, sp, makeAgentConfig())

            val userRuns = userRunRepo.all()
            userRuns.size shouldBe 2
            userRuns.all { it.status == UserRunStatus.PENDING } shouldBe true
            userRuns.map { it.userId }.toSet() shouldBe setOf(userId1, userId2)
        }

        "Phase A: materialise hands the prompt's selected users to the repository, none by default" {
            forAll(
                row(listOf(userId1), setOf(userId1)),
                row(emptyList<UUID>(), emptySet<UUID>()),
            ) { selection, expectedTargets ->
                val sp = makeScheduledPrompt().copy(targetUserIds = selection)
                val run = makeRun(sp)
                val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
                val userRunRepo =
                    mockk<ScheduledPromptUserRunRepository>().also {
                        every { it.materialize(run.id, agentId, namespaceId, expectedTargets) } returns 1
                    }

                executor(
                    spRepo = makeSpRepo(sp),
                    runRepo = runRepo,
                    userRunRepo = userRunRepo,
                    promptService = mockk(relaxed = true),
                    caseService = mockk(relaxed = true),
                    permissionService = mockk(relaxed = true),
                    userService = mockk(relaxed = true),
                ).materialize(run, sp, makeAgentConfig())

                verify(exactly = 1) { userRunRepo.materialize(run.id, agentId, namespaceId, expectedTargets) }
            }
        }

        "Phase A: a selection narrows the users reached, so a LOOP agent deployed to two users passes with one selected" {
            val sp = makeScheduledPrompt().copy(targetUserIds = listOf(userId1))
            val run = makeRun(sp)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo = makeUserRunRepo(setOf(userId1, userId2))

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = mockk(relaxed = true),
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = mockk(relaxed = true),
            ).materialize(run, sp, makeAgentConfig().copy(executionMode = ExecutionMode.LOOP))

            userRunRepo.all().map { it.userId } shouldBe listOf(userId1)
            runRepo.findById(run.id)!!.status shouldBe RunStatus.RUNNING
        }

        "Phase A: materialise transitions Run to RUNNING" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo = makeUserRunRepo(setOf(userId1))

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = mockk(relaxed = true),
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = mockk(relaxed = true),
            ).materialize(run, sp, makeAgentConfig())

            val updatedRun = runRepo.all().first { it.id == run.id }
            updatedRun.status shouldBe RunStatus.RUNNING
        }

        "Phase A: materialise is idempotent (double call does not duplicate UserRuns)" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo = makeUserRunRepo(setOf(userId1))

            val exec =
                executor(
                    spRepo = makeSpRepo(sp),
                    runRepo = runRepo,
                    userRunRepo = userRunRepo,
                    promptService = mockk(relaxed = true),
                    caseService = mockk(relaxed = true),
                    permissionService = mockk(relaxed = true),
                    userService = mockk(relaxed = true),
                )
            exec.materialize(run, sp, makeAgentConfig())
            exec.materialize(run, sp, makeAgentConfig())

            userRunRepo.all().size shouldBe 1
        }

        "Phase A: materialise propagates exception from userRunRepository — Run stays CLAIMED" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }

            val throwingUserRunRepo =
                mockk<ScheduledPromptUserRunRepository>().also {
                    every { it.materialize(run.id, agentId, namespaceId) } throws RuntimeException("Simulated Neo4j failure")
                }

            val exec =
                executor(
                    spRepo = makeSpRepo(sp),
                    runRepo = runRepo,
                    userRunRepo = throwingUserRunRepo,
                    promptService = mockk(relaxed = true),
                    caseService = mockk(relaxed = true),
                    permissionService = mockk(relaxed = true),
                    userService = mockk(relaxed = true),
                )

            io.kotest.assertions.throwables.shouldThrow<RuntimeException> {
                exec.materialize(run, sp, makeAgentConfig())
            }

            val updatedRun = runRepo.all().first { it.id == run.id }
            updatedRun.status shouldBe RunStatus.CLAIMED
        }

        "Phase A: platform-scope ScheduledPrompt materialises zero UserRuns and transitions to DONE" {
            val sp = makeScheduledPrompt(nsId = null)
            val run = makeRun(sp)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo = makeUserRunRepo(emptySet())

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = mockk(relaxed = true),
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = mockk(relaxed = true),
            ).materialize(run, sp, makeAgentConfig())

            userRunRepo.all().size shouldBe 0
            val updatedRun = runRepo.all().first { it.id == run.id }
            updatedRun.status shouldBe RunStatus.DONE
        }

        // -------------------------------------------------------------------------
        // Phase B — processUserRun (called directly, internal)
        // -------------------------------------------------------------------------

        "Phase B: processUserRun creates Case, grants ADMIN, and injects @agentName message" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.all().first()
            // Transition to RUNNING so processUserRun can mark it terminal
            userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10)

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig(name = "weekly-agent")
                    it.stubDeployedAccess("weekly-agent")
                }
            val createdCase =
                Case(
                    metadata = EntityMetadata(id = caseId),
                    namespaceId = namespaceId,
                )
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                    every { it.findActiveRuntime(caseId) } returns null
                }
            val permissionService = mockk<PermissionService>(relaxed = true)
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = permissionService,
                userService = userService,
            ).processUserRun(userRun)

            val caseSlot = slot<Case>()
            verify(exactly = 1) { caseService.create(capture(caseSlot), any()) }
            caseSlot.captured.title shouldBe "Weekly Digest"
            verify(exactly = 1) {
                permissionService.grantPermission(
                    userId1.toString(),
                    EntityType.CASE,
                    caseId.toString(),
                    PermissionRelation.ADMIN,
                )
            }
            val actorSlot = slot<Actor>()
            val contentSlot = slot<List<MessageContent>>()
            verify(exactly = 1) {
                caseService.addMessage(
                    caseId = caseId,
                    actor = capture(actorSlot),
                    content = capture(contentSlot),
                )
            }
            actorSlot.captured.role shouldBe ActorRole.USER
            actorSlot.captured.id shouldBe userId1.toString()
            val text =
                contentSlot.captured
                    .filterIsInstance<MessageContent.Text>()
                    .first()
                    .content
            text shouldBe "@weekly-agent Run your weekly digest report."
        }

        // -------------------------------------------------------------------------
        // Phase B — worktree opt-in (#1862)
        // -------------------------------------------------------------------------

        "Phase B: a schedule without the worktree option creates its Case with worktree = false, never leaving it to the namespace" {
            // Regression for #1862: the one-argument create() means worktree = null, i.e. "the namespace decides",
            // which equipped every scheduled run in a namespace with automatic worktrees.
            val caseService = idleCaseService()

            val updated = processOneUserRun(makeScheduledPrompt(), caseService)

            updated.status shouldBe UserRunStatus.DONE
            verify(exactly = 1) { caseService.create(any(), false) }
            verify(exactly = 0) { caseService.create(any()) }
            verify(exactly = 0) { caseService.create(any(), true) }
            verify(exactly = 0) { caseService.create(any(), null) }
        }

        "Phase B: a schedule with the worktree option creates its Case with worktree = true" {
            val caseService = idleCaseService()

            val updated = processOneUserRun(makeScheduledPrompt(worktree = true), caseService)

            updated.status shouldBe UserRunStatus.DONE
            verify(exactly = 1) { caseService.create(any(), true) }
            verify(exactly = 0) { caseService.create(any(), false) }
            verify(exactly = 0) { caseService.create(any()) }
        }

        "Phase B: a required worktree that cannot be created fails the UserRun with the reason and injects no message" {
            val reason = "Cannot create a worktree for this case: its namespace does not create worktrees"
            val caseService = mockk<CaseService>(relaxed = true).also {
                every { it.create(any(), true) } throws ConflictException(reason)
            }
            val permissionService = mockk<PermissionService>(relaxed = true)

            val updated = processOneUserRun(makeScheduledPrompt(worktree = true), caseService, permissionService)

            updated.status shouldBe UserRunStatus.FAILED
            updated.error shouldBe reason
            verify(exactly = 0) { caseService.addMessage(any(), any(), any(), any(), any(), any(), any(), any()) }
            verify(exactly = 0) { permissionService.grantPermission(any(), any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // Phase B: prompt or agent not found — UserRun marked FAILED
        // -------------------------------------------------------------------------

        "Phase B: prompt template not found marks UserRun FAILED" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns null
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.FAILED
            updated.error shouldBe "PromptTemplate $promptTemplateId not found"
        }

        "Phase B: prompt template with empty content marks UserRun FAILED" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate(content = "")
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.FAILED
            updated.error shouldBe "PromptTemplate $promptTemplateId has empty content"
        }

        // -------------------------------------------------------------------------
        // Phase B — monitorLaunch via statusFlow
        // -------------------------------------------------------------------------

        "Phase B: monitorLaunch closes UserRun as DONE when runtime reaches IDLE" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val runtime =
                mockk<CaseRuntime>(relaxed = true).also {
                    every { it.statusFlow } returns MutableStateFlow(CaseStatus.IDLE)
                }
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns runtime
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            userRunRepo.all().first { it.id == userRun.id }.status shouldBe UserRunStatus.DONE
        }

        "Phase B: monitorLaunch closes UserRun as FAILED when runtime reaches ERROR" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val runtime =
                mockk<CaseRuntime>(relaxed = true).also {
                    every { it.statusFlow } returns MutableStateFlow(CaseStatus.ERROR)
                }
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns runtime
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.FAILED
            updated.error shouldBe "Case reached terminal status ERROR"
        }

        "Phase B: monitorLaunch closes UserRun as TIMEOUT on timeout (Case still RUNNING)" {
            val shortTimeoutProperties =
                SchedulerProperties(
                    batchSize = 5,
                    launchTimeoutSeconds = 0L,
                    leaseMinutes = 30L,
                )

            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val statusFlow = MutableStateFlow(CaseStatus.RUNNING)
            val runtime =
                mockk<CaseRuntime>(relaxed = true).also {
                    every { it.statusFlow } returns statusFlow
                }
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns runtime
                }

            ScheduledPromptExecutor(
                scheduledPromptRepository = makeSpRepo(sp),
                runRepository = runRepo,
                userRunRepository = userRunRepo,
                userService = userService,
                promptService = promptService,
                agentConfigService = agentConfigService,
                permissionService = mockk(relaxed = true),
                userSessionContextResolver = UserSessionContextResolver(),
                caseService = caseService,
                objectMapper = objectMapper,
                properties = shortTimeoutProperties,
                clock = clock,
                caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
            ).processUserRun(userRun)

            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.TIMEOUT
        }

        // -------------------------------------------------------------------------
        // Phase B — scheduledPromptId propagation
        // -------------------------------------------------------------------------

        "Phase B: Case created by ScheduledPrompt carries scheduledPromptId" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val caseSlot = slot<Case>()
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(capture(caseSlot), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns null
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            caseSlot.captured.scheduledPromptId shouldBe sp.id
        }

        // -------------------------------------------------------------------------
        // Phase B — prompt translation
        // -------------------------------------------------------------------------

        "Phase B: prompt content and case title are translated when user has preferredLanguage" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            // Prompt with sourceLanguage="en", title mirrors scheduledPrompt.name
            val prompt =
                makePromptTemplate().copy(
                    sourceLanguage = "en",
                    title = sp.name,
                )
            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns prompt
                    every {
                        it.translate(
                            id = promptTemplateId,
                            targetLanguage = "it",
                            callerNamespaceId = namespaceId,
                        )
                    } returns
                        PromptTranslation(
                            title = "Sintesi settimanale",
                            content = listOf("Esegui il report settimanale."),
                        )
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userWithLanguage = user1.copy(preferredLanguage = "it")
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns userWithLanguage
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val caseSlot = slot<Case>()
            val contentSlot = slot<List<MessageContent>>()
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(capture(caseSlot), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns null
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            // Case title should be the translated scheduledPrompt name
            caseSlot.captured.title shouldBe "Sintesi settimanale"

            // Message content should be the translated prompt content
            verify(exactly = 1) {
                caseService.addMessage(
                    caseId = caseId,
                    actor = any(),
                    content = capture(contentSlot),
                    sessionContext = any(),
                )
            }
            val text =
                contentSlot.captured
                    .filterIsInstance<MessageContent.Text>()
                    .first()
                    .content
            text shouldBe "@weekly-agent Esegui il report settimanale."
        }

        "Phase B: translation is skipped when preferredLanguage matches prompt sourceLanguage" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate().copy(sourceLanguage = "en")
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            // User's preferredLanguage matches the prompt's sourceLanguage
            val userWithEnglish = user1.copy(preferredLanguage = "en")
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns userWithEnglish
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns null
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            // translate() must never be called — same language, no translation needed
            verify(exactly = 0) { promptService.translate(any(), any(), any()) }
        }

        "Phase B: translation failure falls back to original content and title" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns
                        makePromptTemplate().copy(
                            sourceLanguage = "en",
                            title = sp.name,
                        )
                    every {
                        it.translate(any(), any(), any())
                    } throws RuntimeException("No AI model configured")
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userWithLanguage = user1.copy(preferredLanguage = "it")
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns userWithLanguage
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val caseSlot = slot<Case>()
            val contentSlot = slot<List<MessageContent>>()
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(capture(caseSlot), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns null
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            // Falls back to original English title and content — UserRun still completes
            caseSlot.captured.title shouldBe sp.name
            verify(exactly = 1) {
                caseService.addMessage(
                    caseId = caseId,
                    actor = any(),
                    content = capture(contentSlot),
                    sessionContext = any(),
                )
            }
            val text =
                contentSlot.captured
                    .filterIsInstance<MessageContent.Text>()
                    .first()
                    .content
            text shouldBe "@weekly-agent Run your weekly digest report."
            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.DONE
        }

        // -------------------------------------------------------------------------
        // Phase B — UserContextProvider enrichment
        // -------------------------------------------------------------------------

        "Phase B: preferredLanguage from user is injected into sessionContext when no provider" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userWithLanguage = user1.copy(preferredLanguage = "fr")
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns userWithLanguage
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns null
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            val sessionContextSlot = slot<Map<String, Any?>>()
            verify(exactly = 1) {
                caseService.addMessage(
                    caseId = caseId,
                    actor = any(),
                    content = any(),
                    sessionContext = capture(sessionContextSlot),
                )
            }
            sessionContextSlot.captured["preferredLanguage"] shouldBe "fr"
        }

        "Phase B: preferredLanguage is not injected when user has no preferredLanguage set" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            // user1 has no preferredLanguage (null)
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns null
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            // addMessage must be called with null sessionContext (no language, no provider)
            verify(exactly = 1) {
                caseService.addMessage(
                    caseId = caseId,
                    actor = any(),
                    content = any(),
                )
            }
        }

        "Phase B: user preferredLanguage wins over provider sessionContext on key conflict" {
            // The UserContextProvider supplies business context (talent profile, etc.), not
            // language preference. If a provider happens to also send 'preferredLanguage',
            // the user's stored setting must still win — it is the authoritative source.
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userWithLanguage = user1.copy(preferredLanguage = "fr")
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns userWithLanguage
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns null
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                }
            // Provider also sends 'preferredLanguage' — should NOT override the user's stored value
            val providerContext = mapOf("preferredLanguage" to "de", "userContext" to mapOf("talentId" to "t1"))
            val provider =
                mockk<UserContextProvider>().also {
                    every { it.provideUserContext(userWithLanguage.externalId, namespaceId) } returns
                        UserContextResult.Success(providerContext)
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
                userSessionContextResolver = UserSessionContextResolver(provider),
            ).processUserRun(userRun)

            val sessionContextSlot = slot<Map<String, Any?>>()
            verify(exactly = 1) {
                caseService.addMessage(
                    caseId = caseId,
                    actor = any(),
                    content = any(),
                    sessionContext = capture(sessionContextSlot),
                )
            }
            // User's stored "fr" wins — provider cannot override language preference
            sessionContextSlot.captured["preferredLanguage"] shouldBe "fr"
            // Provider's other context is still present
            @Suppress("UNCHECKED_CAST")
            (sessionContextSlot.captured["userContext"] as Map<String, Any?>)["talentId"] shouldBe "t1"
        }

        "Phase B: flowConfiguration is sent as a plain map in the sessionContext, with the SOURCE prompt overriding " +
            "any stored act.prompt, winning over a provider key" {
                // the stored act.prompt must be overridden by the source content of the scheduled prompt
                val stored =
                    ObjectMapper().readTree(
                        """{"search": {"tool": "searchAgentUsers", "params": {"agentConfigId": "abc"}}, "act": {"agentName": "Caretaker", "prompt": "stored prompt"}}""",
                    )
                val sp = makeScheduledPrompt().copy(flowConfiguration = stored)
                val run = makeRun(sp).copy(status = RunStatus.RUNNING)
                val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
                val userRunRepo =
                    makeUserRunRepo(setOf(userId1)).also {
                        it.materialize(run.id, agentId, namespaceId)
                    }
                val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

                val promptService =
                    mockk<PromptService>().also {
                        every { it.findById(promptTemplateId) } returns makePromptTemplate().copy(sourceLanguage = "en", title = sp.name)
                        every { it.translate(id = promptTemplateId, targetLanguage = "it", callerNamespaceId = namespaceId) } returns
                            PromptTranslation(title = "Sintesi", content = listOf("Esegui il report settimanale."))
                    }
                val agentConfigService =
                    mockk<AgentConfigService>().also {
                        every { it.findById(agentId) } returns makeAgentConfig().copy(executionMode = ExecutionMode.LOOP)
                        it.stubDeployedAccess()
                    }
                val userService =
                    mockk<UserService>().also {
                        every { it.findById(userId1) } returns user1.copy(preferredLanguage = "it")
                    }
                val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
                val caseService =
                    mockk<CaseService>(relaxed = true).also {
                        every { it.create(any(), any()) } returns createdCase
                        every { it.findActiveRuntime(caseId) } returns null
                        every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                    }
                // the provider sends a key of the same name, and other context that must be kept
                val provider =
                    mockk<UserContextProvider>().also {
                        every { it.provideUserContext(user1.externalId, namespaceId) } returns
                            UserContextResult.Success(
                                mapOf("flowConfiguration" to "from-provider", "userContext" to mapOf("talentId" to "t1")),
                            )
                    }

                executor(
                    spRepo = makeSpRepo(sp),
                    runRepo = runRepo,
                    userRunRepo = userRunRepo,
                    promptService = promptService,
                    agentConfigService = agentConfigService,
                    caseService = caseService,
                    permissionService = mockk(relaxed = true),
                    userService = userService,
                    userSessionContextResolver = UserSessionContextResolver(provider),
                ).processUserRun(userRun)

                val contentSlot = slot<List<MessageContent>>()
                val sessionContextSlot = slot<Map<String, Any?>>()
                verify(exactly = 1) {
                    caseService.addMessage(
                        caseId = caseId,
                        actor = any(),
                        content = capture(contentSlot),
                        sessionContext = capture(sessionContextSlot),
                    )
                }
                // the message to the loop agent itself is translated for its user, as before
                contentSlot.captured
                    .filterIsInstance<MessageContent.Text>()
                    .first()
                    .content shouldBe
                    "@weekly-agent Esegui il report settimanale."
                val context = sessionContextSlot.captured
                context["preferredLanguage"] shouldBe "it"
                // the cases the loop starts are for other users: their prompt is the untranslated source content
                context["flowConfiguration"] shouldBe
                    mapOf(
                        "search" to mapOf("tool" to "searchAgentUsers", "params" to mapOf("agentConfigId" to "abc")),
                        "act" to mapOf("agentName" to "Caretaker", "prompt" to "Run your weekly digest report."),
                    )
                context["userContext"] shouldBe mapOf("talentId" to "t1")
                // the stored configuration itself is left untouched
                stored["act"]["prompt"].asText() shouldBe "stored prompt"
            }

        "Phase B: a flowConfiguration without a usable act block is sent as stored, without creating an act or injecting the prompt" {
            forAll(
                row(
                    """{"search": {"tool": "searchAgentUsers"}}""",
                    mapOf<String, Any?>("search" to mapOf("tool" to "searchAgentUsers")),
                ),
                row(
                    """{"search": {"tool": "searchAgentUsers"}, "act": null}""",
                    mapOf<String, Any?>("search" to mapOf("tool" to "searchAgentUsers"), "act" to null),
                ),
            ) { stored, expected ->
                val sp = makeScheduledPrompt().copy(flowConfiguration = ObjectMapper().readTree(stored))
                val run = makeRun(sp).copy(status = RunStatus.RUNNING)
                val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
                val userRunRepo =
                    makeUserRunRepo(setOf(userId1)).also {
                        it.materialize(run.id, agentId, namespaceId)
                    }
                val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

                val promptService =
                    mockk<PromptService>().also {
                        every { it.findById(promptTemplateId) } returns makePromptTemplate()
                    }
                val agentConfigService =
                    mockk<AgentConfigService>().also {
                        every { it.findById(agentId) } returns makeAgentConfig().copy(executionMode = ExecutionMode.LOOP)
                        it.stubDeployedAccess()
                    }
                val userService =
                    mockk<UserService>().also {
                        every { it.findById(userId1) } returns user1
                    }
                val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
                val caseService =
                    mockk<CaseService>(relaxed = true).also {
                        every { it.create(any(), any()) } returns createdCase
                        every { it.findActiveRuntime(caseId) } returns null
                        every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                    }

                executor(
                    spRepo = makeSpRepo(sp),
                    runRepo = runRepo,
                    userRunRepo = userRunRepo,
                    promptService = promptService,
                    agentConfigService = agentConfigService,
                    caseService = caseService,
                    permissionService = mockk(relaxed = true),
                    userService = userService,
                ).processUserRun(userRun)

                val sessionContextSlot = slot<Map<String, Any?>>()
                verify(exactly = 1) {
                    caseService.addMessage(
                        caseId = caseId,
                        actor = any(),
                        content = any(),
                        sessionContext = capture(sessionContextSlot),
                    )
                }
                sessionContextSlot.captured["flowConfiguration"] shouldBe expected
            }
        }

        "Phase B: a flowConfiguration whose agent is no longer LOOP fails the UserRun, with no Case and no message" {
            val flowConfiguration =
                ObjectMapper().readTree(
                    """{"search": {"tool": "searchAgentUsers"}, "act": {"agentName": "Caretaker"}}""",
                )
            forAll(
                row(ExecutionMode.SIMPLE),
                row(ExecutionMode.ADVANCED),
            ) { mode ->
                val sp = makeScheduledPrompt().copy(flowConfiguration = flowConfiguration)
                val run = makeRun(sp).copy(status = RunStatus.RUNNING)
                val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
                val userRunRepo =
                    makeUserRunRepo(setOf(userId1)).also {
                        it.materialize(run.id, agentId, namespaceId)
                    }
                val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

                val promptService =
                    mockk<PromptService>().also {
                        every { it.findById(promptTemplateId) } returns makePromptTemplate()
                    }
                val agentConfigService =
                    mockk<AgentConfigService>().also {
                        every { it.findById(agentId) } returns makeAgentConfig().copy(executionMode = mode)
                        it.stubDeployedAccess()
                    }
                val userService =
                    mockk<UserService>().also {
                        every { it.findById(userId1) } returns user1
                    }
                val caseService = mockk<CaseService>(relaxed = true)

                executor(
                    spRepo = makeSpRepo(sp),
                    runRepo = runRepo,
                    userRunRepo = userRunRepo,
                    promptService = promptService,
                    agentConfigService = agentConfigService,
                    caseService = caseService,
                    permissionService = mockk(relaxed = true),
                    userService = userService,
                ).processUserRun(userRun)

                val updated = userRunRepo.all().first { it.id == userRun.id }
                updated.status shouldBe UserRunStatus.FAILED
                updated.error.orEmpty() shouldContain "LOOP"
                updated.error.orEmpty() shouldContain mode.name
                verify(exactly = 0) { caseService.create(any(), any()) }
                verify(exactly = 0) {
                    caseService.addMessage(caseId = any(), actor = any(), content = any(), sessionContext = any())
                }
            }
        }

        "Phase B: sessionContext from UserContextProvider is forwarded to addMessage" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns null
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                }
            val expectedContext = mapOf("userContext" to mapOf("talentId" to "t1"))
            val provider =
                mockk<UserContextProvider>().also {
                    every { it.provideUserContext(user1.externalId, namespaceId) } returns UserContextResult.Success(expectedContext)
                }
            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
                userSessionContextResolver = UserSessionContextResolver(provider),
            ).processUserRun(userRun)

            val sessionContextSlot = slot<Map<String, Any?>>()
            verify(exactly = 1) {
                caseService.addMessage(
                    caseId = caseId,
                    actor = any(),
                    content = any(),
                    sessionContext = capture(sessionContextSlot),
                )
            }
            sessionContextSlot.captured shouldBe expectedContext
        }

        "Phase B: UserContextProvider throws unexpectedly — UserRun stays RUNNING (treated as transient)" {
            // An unexpected exception from provideUserContext is treated as a transient failure:
            // the UserRun is NOT marked terminal so the lease expiry mechanism can reclaim it.
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val provider =
                mockk<UserContextProvider>().also {
                    every { it.provideUserContext(any(), any()) } throws RuntimeException("Copilot unreachable")
                }
            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = userService,
                userSessionContextResolver = UserSessionContextResolver(provider),
            ).processUserRun(userRun)

            // UserRun stays RUNNING — transient failure, lease will expire and it will be reclaimed
            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.RUNNING
        }

        "Phase B: UserContextProvider returns PermanentFailure — UserRun marked FAILED immediately" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val provider =
                mockk<UserContextProvider>().also {
                    every { it.provideUserContext(any(), any()) } returns
                        UserContextResult.PermanentFailure("User not found in external system (404)")
                }
            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = userService,
                userSessionContextResolver = UserSessionContextResolver(provider),
            ).processUserRun(userRun)

            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.FAILED
            updated.error shouldBe "User not found in external system (404)"
        }

        "Phase B: UserContextProvider returns TransientFailure — UserRun stays RUNNING for reclaim" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val provider =
                mockk<UserContextProvider>().also {
                    every { it.provideUserContext(any(), any()) } returns
                        UserContextResult.TransientFailure("External service timeout (503)")
                }
            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = userService,
                userSessionContextResolver = UserSessionContextResolver(provider),
            ).processUserRun(userRun)

            // UserRun stays RUNNING — lease will expire and it will be reclaimed on next tick
            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.RUNNING
        }

        // -------------------------------------------------------------------------
        // Phase B — error handling in processUserRun
        // -------------------------------------------------------------------------

        "processUserRun: resolveContext throws (findById returns null for run) → markFailed called" {
            // runRepository.findById returns null → resolveContext throws IllegalStateException
            // → catch block in processUserRun calls markFailed → userRunRepository.markTerminal FAILED
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            // runRepository that throws on findById
            val throwingRunRepo =
                mockk<ScheduledPromptRunRepository>().also {
                    every { it.findById(run.id) } throws RuntimeException("DB unavailable")
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = throwingRunRepo,
                userRunRepo = userRunRepo,
                promptService = mockk(relaxed = true),
                agentConfigService = mockk(relaxed = true),
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = mockk(relaxed = true),
            ).processUserRun(userRun)

            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.FAILED
        }

        "processUserRun: markFailed fails (DB down) → exception swallowed, no rethrow" {
            // Both resolveContext (findById) and markTerminal throw → processUserRun must not propagate
            val sp = makeScheduledPrompt()
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(UUID.randomUUID(), agentId, namespaceId)
                }
            // Claim a userRun from the in-memory repo so we have a valid id
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            // runRepository throws → resolveContext throws → catch block → markFailed called
            val throwingRunRepo =
                mockk<ScheduledPromptRunRepository>().also {
                    every { it.findById(any()) } throws RuntimeException("DB unavailable")
                }
            // userRunRepository also throws on markTerminal → markFailed swallows the error
            val throwingUserRunRepo =
                mockk<ScheduledPromptUserRunRepository>().also {
                    every { it.markTerminal(any(), any(), any(), any()) } throws RuntimeException("DB also down")
                }

            // Must not throw — the exception in markFailed is swallowed by runCatching in markFailed
            executor(
                spRepo = makeSpRepo(sp),
                runRepo = throwingRunRepo,
                userRunRepo = throwingUserRunRepo,
                promptService = mockk(relaxed = true),
                agentConfigService = mockk(relaxed = true),
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = mockk(relaxed = true),
            ).processUserRun(userRun)
            // No assertion needed — the test passes if no exception is thrown
        }

        "processUserRun: markTerminal fails after successful case creation → UserRun stays RUNNING (at-least-once)" {
            // resolveContext and createAndInjectCase succeed, but markTerminal (called from closeUserRun)
            // throws — the UserRun stays RUNNING (lease expires and is reclaimed: at-least-once delivery)
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val realRunRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    // No active runtime → closeUserRun is called with findById result
                    every { it.findActiveRuntime(caseId) } returns null
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                }

            // Wrap userRunRepo to make markTerminal throw on the first call (from closeUserRun)
            // but still track the actual state so we can verify the UserRun stays RUNNING
            val throwingOnMarkTerminalRepo =
                object : ScheduledPromptUserRunRepository by userRunRepo {
                    override fun markTerminal(
                        id: UUID,
                        status: UserRunStatus,
                        now: Instant,
                        error: String?,
                    ): ScheduledPromptUserRun = throw RuntimeException("DB write failed")
                }

            // processUserRun catches the exception from closeUserRun → calls markFailed
            // but markFailed also uses the same repo (throwingOnMarkTerminalRepo) → also throws
            // → runCatching in markFailed swallows it → no rethrow from processUserRun
            executor(
                spRepo = makeSpRepo(sp),
                runRepo = realRunRepo,
                userRunRepo = throwingOnMarkTerminalRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            // The original in-memory repo still shows the UserRun as RUNNING (markTerminal was never persisted)
            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.RUNNING
        }

        // -------------------------------------------------------------------------
        // Consumer loop — real coroutine loop tests
        // -------------------------------------------------------------------------

        "consumer loop: N UserRuns are all processed by the real coroutine loop" {
            // Verify that the real producer/channel/worker loop processes all PENDING UserRuns.
            // Uses UnconfinedTestDispatcher so coroutines run eagerly without real threads.
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userIds = (1..10).map { UUID.randomUUID() }.toSet()
            val userRunRepo = InMemoryScheduledPromptUserRunRepository { _, _ -> userIds }
            userRunRepo.materialize(run.id, agentId, namespaceId)

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    every { it.findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns listOf(makeAgentConfig())
                }
            val userService =
                mockk<UserService>().also { svc ->
                    userIds.forEach { uid ->
                        every { svc.findById(uid) } returns
                            User(
                                metadata = EntityMetadata(id = uid),
                                externalId = "$uid@example.com",
                                firstname = "User",
                                lastname = uid.toString().take(6),
                            )
                    }
                }
            // Each Case immediately reaches IDLE so processUserRun marks UserRun DONE quickly.
            val runtimeMap = mutableMapOf<UUID, CaseRuntime>()
            val caseService =
                mockk<CaseService>(relaxed = true).also { svc ->
                    every { svc.create(any(), any()) } answers {
                        val id = UUID.randomUUID()
                        val flow = MutableStateFlow(CaseStatus.IDLE)
                        val rt = mockk<CaseRuntime>(relaxed = true).also { every { it.statusFlow } returns flow }
                        runtimeMap[id] = rt
                        Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId)
                    }
                    every { svc.findActiveRuntime(any()) } answers { runtimeMap[firstArg<UUID>()] }
                }

            val testDispatcher = UnconfinedTestDispatcher()
            val exec =
                ScheduledPromptExecutor(
                    scheduledPromptRepository = makeSpRepo(sp),
                    runRepository = runRepo,
                    userRunRepository = userRunRepo,
                    userService = userService,
                    promptService = promptService,
                    agentConfigService = agentConfigService,
                    permissionService = mockk(relaxed = true),
                    userSessionContextResolver = UserSessionContextResolver(),
                    caseService = caseService,
                    objectMapper = objectMapper,
                properties = SchedulerProperties(batchSize = 5, leaseMinutes = 30L, emptyPollDelayMs = 10L),
                clock = clock,
                dispatcher = testDispatcher,
                caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
            )

            runTest(testDispatcher) {
                exec.start()
                // Poll until all 10 UserRuns are DONE (or timeout after 5 s real time).
                withTimeout(5_000L) {
                    while (userRunRepo.all().count { it.status == UserRunStatus.DONE } < 10) {
                        delay(10L)
                    }
                }
                exec.stop()
            }

            userRunRepo.all().all { it.status == UserRunStatus.DONE } shouldBe true
        }

        "consumer loop: stop() closes channel and workers exit cleanly" {
            // After stop(), isRunning() must return false and no coroutine must keep running.
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userIds = setOf(userId1, userId2)
            val userRunRepo = InMemoryScheduledPromptUserRunRepository { _, _ -> userIds }
            userRunRepo.materialize(run.id, agentId, namespaceId)

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    every { it.findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns listOf(makeAgentConfig())
                }
            val userService =
                mockk<UserService>().also { svc ->
                    every { svc.findById(userId1) } returns user1
                    every { svc.findById(userId2) } returns user2
                }
            val runtimeMap = mutableMapOf<UUID, CaseRuntime>()
            val caseService =
                mockk<CaseService>(relaxed = true).also { svc ->
                    every { svc.create(any(), any()) } answers {
                        val id = UUID.randomUUID()
                        val flow = MutableStateFlow(CaseStatus.IDLE)
                        val rt = mockk<CaseRuntime>(relaxed = true).also { every { it.statusFlow } returns flow }
                        runtimeMap[id] = rt
                        Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId)
                    }
                    every { svc.findActiveRuntime(any()) } answers { runtimeMap[firstArg<UUID>()] }
                }

            val testDispatcher = UnconfinedTestDispatcher()
            val exec =
                ScheduledPromptExecutor(
                    scheduledPromptRepository = makeSpRepo(sp),
                    runRepository = runRepo,
                    userRunRepository = userRunRepo,
                    userService = userService,
                    promptService = promptService,
                    agentConfigService = agentConfigService,
                    permissionService = mockk(relaxed = true),
                    userSessionContextResolver = UserSessionContextResolver(),
                    caseService = caseService,
                    objectMapper = objectMapper,
                properties = SchedulerProperties(batchSize = 5, leaseMinutes = 30L, emptyPollDelayMs = 10L),
                clock = clock,
                dispatcher = testDispatcher,
                caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
            )

            runTest(testDispatcher) {
                exec.start()
                exec.isRunning() shouldBe true
                exec.stop()
            }

            exec.isRunning() shouldBe false
        }

        "consumer loop: worker exception does not stop other workers" {
            // A resolveContext failure on one UserRun must not prevent other UserRuns from completing.
            // We simulate this by making runRepository.findById throw for one specific runId,
            // which causes resolveContext to throw for that UserRun only.
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val normalUserIds = (1..5).map { UUID.randomUUID() }.toSet()
            val failingUserId = UUID.randomUUID()
            val allUserIds = normalUserIds + failingUserId
            val userRunRepo = InMemoryScheduledPromptUserRunRepository { _, _ -> allUserIds }
            userRunRepo.materialize(run.id, agentId, namespaceId)

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    every { it.findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns listOf(makeAgentConfig())
                }
            val userService =
                mockk<UserService>().also { svc ->
                    normalUserIds.forEach { uid ->
                        every { svc.findById(uid) } returns
                            User(
                                metadata = EntityMetadata(id = uid),
                                externalId = "$uid@example.com",
                                firstname = "User",
                                lastname = uid.toString().take(6),
                            )
                    }
                    // Simulate missing user for the failing UserRun — resolveContext will throw.
                    every { svc.findById(failingUserId) } returns null
                }
            val runtimeMap = mutableMapOf<UUID, CaseRuntime>()
            val caseService =
                mockk<CaseService>(relaxed = true).also { svc ->
                    every { svc.create(any(), any()) } answers {
                        val id = UUID.randomUUID()
                        val flow = MutableStateFlow(CaseStatus.IDLE)
                        val rt = mockk<CaseRuntime>(relaxed = true).also { every { it.statusFlow } returns flow }
                        runtimeMap[id] = rt
                        Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId)
                    }
                    every { svc.findActiveRuntime(any()) } answers { runtimeMap[firstArg<UUID>()] }
                }

            val testDispatcher = UnconfinedTestDispatcher()
            val exec =
                ScheduledPromptExecutor(
                    scheduledPromptRepository = makeSpRepo(sp),
                    runRepository = runRepo,
                    userRunRepository = userRunRepo,
                    userService = userService,
                    promptService = promptService,
                    agentConfigService = agentConfigService,
                    permissionService = mockk(relaxed = true),
                    userSessionContextResolver = UserSessionContextResolver(),
                    caseService = caseService,
                    objectMapper = objectMapper,
                properties = SchedulerProperties(batchSize = 10, leaseMinutes = 30L, emptyPollDelayMs = 10L),
                clock = clock,
                dispatcher = testDispatcher,
                caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
            )

            runTest(testDispatcher) {
                exec.start()
                // Wait until all 6 UserRuns reach a terminal state (DONE or FAILED).
                withTimeout(5_000L) {
                    while (userRunRepo.all().count { it.status == UserRunStatus.DONE || it.status == UserRunStatus.FAILED } <
                        allUserIds.size
                    ) {
                        delay(10L)
                    }
                }
                exec.stop()
            }

            // The 5 normal UserRuns must be DONE.
            val doneRuns = userRunRepo.all().filter { it.status == UserRunStatus.DONE }
            doneRuns.size shouldBe normalUserIds.size
            // The failing UserRun must be FAILED.
            val failedRun = userRunRepo.all().first { it.userId == failingUserId }
            failedRun.status shouldBe UserRunStatus.FAILED
        }

        // -------------------------------------------------------------------------
        // Consumer loop — execution window guard (Phase B)
        // -------------------------------------------------------------------------

        "consumer loop: poller does not claim any UserRun when outside the execution window" {
            // Arrange: 3 PENDING UserRuns exist, but the clock is fixed to a time outside the
            // configured window. The poller must delay on every iteration without ever calling
            // claimBatch, so all UserRuns remain PENDING throughout.
            //
            // clock is fixed to 2026-01-01T09:00:00Z (Thursday 09:00 UTC).
            // Window: FRIDAY 22:00 → MONDAY 05:00 (weekend only) — Thursday is outside.
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userIds = (1..3).map { UUID.randomUUID() }.toSet()
            val userRunRepo = InMemoryScheduledPromptUserRunRepository { _, _ -> userIds }
            userRunRepo.materialize(run.id, agentId, namespaceId)

            // Spy on userRunRepo so we can assert claimBatch is never called.
            val spyUserRunRepo = spyk(userRunRepo)

            // Real ExecutionWindowService with the fixed clock — Thursday 09:00 is outside
            // the weekend-only window, so isWithinExecutionWindow() returns false.
            val closedWindowService =
                ExecutionWindowService(
                    properties = SchedulerProperties(windows = listOf("FRIDAY 22:00", "MONDAY 05:00")),
                    clock = clock,
                )

            val testDispatcher = UnconfinedTestDispatcher()
            val exec =
                ScheduledPromptExecutor(
                    scheduledPromptRepository = makeSpRepo(sp),
                    runRepository = runRepo,
                    userRunRepository = spyUserRunRepo,
                    userService = mockk(relaxed = true),
                    promptService = mockk(relaxed = true),
                    agentConfigService = mockk(relaxed = true),
                    permissionService = mockk(relaxed = true),
                    userSessionContextResolver = UserSessionContextResolver(),
                    caseService = mockk(relaxed = true),
                    objectMapper = objectMapper,
                properties = SchedulerProperties(batchSize = 5, leaseMinutes = 30L, pausedPollDelayMs = 10L),
                clock = clock,
                dispatcher = testDispatcher,
                executionWindowService = closedWindowService,
                caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
            )

            runTest(testDispatcher) {
                exec.start()
                // All coroutines (poller, workers, and this test body) share the same
                // TestCoroutineScheduler because testDispatcher was created with
                // UnconfinedTestDispatcher() and passed to runTest — runTest reuses its
                // scheduler. delay() therefore advances virtual time, not real time:
                // 200ms virtual = 200/10 = 20 poller iterations, instant in wall-clock time.
                delay(200L)
                exec.stop()
            }

            // claimBatch must never have been called — the poller only delayed.
            verify(exactly = 0) { spyUserRunRepo.claimBatch(any(), any()) }
            // All UserRuns must still be PENDING.
            userRunRepo.all().all { it.status == UserRunStatus.PENDING } shouldBe true
        }

        "Phase B: UserContextProvider returns Success(null) — UserRun completes normally with a warn log" {
            // Success(null) means the provider intentionally produced no context.
            // Execution must continue (UserRun reaches DONE), but a warn log is emitted.
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess()
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns null
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                }
            // Provider returns Success(null) — intentional no-context
            val provider =
                mockk<UserContextProvider>().also {
                    every { it.provideUserContext(user1.externalId, namespaceId) } returns UserContextResult.Success(null)
                }
            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
                userSessionContextResolver = UserSessionContextResolver(provider),
            ).processUserRun(userRun)

            // Execution completes normally — UserRun is DONE
            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.DONE
            // addMessage is called with null sessionContext (default parameter)
            verify(exactly = 1) {
                caseService.addMessage(
                    caseId = caseId,
                    actor = any(),
                    content = any(),
                )
            }
        }

        // -------------------------------------------------------------------------
        // Phase B — access check before Case creation
        // -------------------------------------------------------------------------

        "Phase B: user no longer in deployment graph — UserRun marked DONE, no Case created" {
            // Simulates a user who lost deployment access between materialisation and execution
            // (e.g. left the group, group soft-deleted, DEPLOYED_TO edge removed).
            // Uses the same findDeployedByNamespaceIdAndUserIdAndName check as the @mention flow.
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubNoDeployedAccess() // user lost deployment access
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val caseService = mockk<CaseService>(relaxed = true)

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.DONE
            updated.error shouldBe null
            verify(exactly = 0) { caseService.create(any(), any()) }
            verify(exactly = 0) { caseService.create(any()) }
        }

        "Phase B: user still in deployment graph — Case is created normally" {
            // Confirms the happy path: deployment access still present, Case created.
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns makeAgentConfig()
                    it.stubDeployedAccess() // user still in deployment graph
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }
            val createdCase = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            val caseService =
                mockk<CaseService>(relaxed = true).also {
                    every { it.create(any(), any()) } returns createdCase
                    every { it.findActiveRuntime(caseId) } returns null
                    every { it.findById(caseId) } returns createdCase.copy(status = CaseStatus.IDLE)
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = caseService,
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.DONE
            verify(exactly = 1) { caseService.create(any(), false) }
        }

        "Phase B: agent config not found marks UserRun FAILED" {
            val sp = makeScheduledPrompt()
            val run = makeRun(sp).copy(status = RunStatus.RUNNING)
            val runRepo = InMemoryScheduledPromptRunRepository().also { it.insert(run) }
            val userRunRepo =
                makeUserRunRepo(setOf(userId1)).also {
                    it.materialize(run.id, agentId, namespaceId)
                }
            val userRun = userRunRepo.claimBatch(java.time.Duration.ofMinutes(30), 10).first()

            val promptService =
                mockk<PromptService>().also {
                    every { it.findById(promptTemplateId) } returns makePromptTemplate()
                }
            val agentConfigService =
                mockk<AgentConfigService>().also {
                    every { it.findById(agentId) } returns null
                }
            val userService =
                mockk<UserService>().also {
                    every { it.findById(userId1) } returns user1
                }

            executor(
                spRepo = makeSpRepo(sp),
                runRepo = runRepo,
                userRunRepo = userRunRepo,
                promptService = promptService,
                agentConfigService = agentConfigService,
                caseService = mockk(relaxed = true),
                permissionService = mockk(relaxed = true),
                userService = userService,
            ).processUserRun(userRun)

            val updated = userRunRepo.all().first { it.id == userRun.id }
            updated.status shouldBe UserRunStatus.FAILED
            updated.error shouldBe "AgentConfig $agentId not found"
        }
    }
}
