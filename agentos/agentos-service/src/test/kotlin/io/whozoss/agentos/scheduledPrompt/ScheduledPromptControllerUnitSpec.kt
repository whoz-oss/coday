package io.whozoss.agentos.scheduledPrompt

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.NullNode
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.entity.ExternalIdentifierResolver
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.OverlayScopeAuthorizer
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.scheduledPrompt.PlanningDto
import io.whozoss.agentos.sdk.api.scheduledPrompt.RecurrenceDto
import io.whozoss.agentos.sdk.api.scheduledPrompt.ScheduledPromptDto
import io.whozoss.agentos.sdk.api.scheduledPrompt.ScheduledPromptGenerationRequest
import io.whozoss.agentos.sdk.api.scheduledPrompt.ScheduledPromptGenerationResult
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerEndType
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerUnit
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.security.access.AccessDeniedException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

class ScheduledPromptControllerUnitSpec : StringSpec({

    val service = mockk<ScheduledPromptService>(relaxed = true)
    val namespaceService = mockk<NamespaceService>(relaxed = true)
    val userService = mockk<UserService>(relaxed = true)
    val permissionService = mockk<PermissionService>(relaxed = true)
    // Real instances (not mocked): preserve the id-vs-externalId resolution and scope
    // authorization behaviour that used to be inlined in the controller, backed by the
    // same namespaceService/userService/permissionService mocks.
    val externalIdentifierResolver = ExternalIdentifierResolver(namespaceService, userService)
    val overlayScopeAuthorizer = OverlayScopeAuthorizer(permissionService, userService, externalIdentifierResolver)
    val generationService = mockk<ScheduledPromptGenerationService>()
    val loopTestRunService = mockk<io.whozoss.agentos.workflow.LoopTestRunService>()
    val controller = ScheduledPromptController(
        service, userService, permissionService, overlayScopeAuthorizer, generationService, loopTestRunService,
    )

    val namespaceId: UUID = UUID.randomUUID()
    val agentConfigId: UUID = UUID.randomUUID()
    val promptId: UUID = UUID.randomUUID()
    val userId: UUID = UUID.randomUUID()
    val promptContent = "Hello, world!"
    val today: LocalDate = LocalDate.of(2026, 1, 1)

    fun adminUser() = User(metadata = EntityMetadata(id = userId), externalId = "u", isAdmin = true)
    fun regularUser() = User(metadata = EntityMetadata(id = userId), externalId = "u", isAdmin = false)

    fun recurrenceDto(
        unit: SchedulerUnit = SchedulerUnit.WEEK,
        days: List<DayOfWeek> = emptyList(),
        timeUtc: LocalTime = LocalTime.of(8, 0),
    ) = RecurrenceDto(unit = unit, days = days, timeUtc = timeUtc)

    fun planningDto(
        startDate: LocalDate = today,
        endType: SchedulerEndType = SchedulerEndType.NEVER,
        endDate: LocalDate? = null,
        maxOccurrenceCount: Int? = null,
    ) = PlanningDto(startDate = startDate, endType = endType, endDate = endDate, maxOccurrenceCount = maxOccurrenceCount)

    val fixedNextRun: Instant = Instant.parse("2026-01-01T08:00:00Z")

    fun sp(
        id: UUID = UUID.randomUUID(),
        name: String = "my-prompt",
        nsId: UUID? = namespaceId,
        uid: UUID? = null,
        enabled: Boolean = true,
        recurrence: Recurrence = Recurrence(unit = SchedulerUnit.WEEK, timeUtc = LocalTime.of(8, 0)),
        planning: Planning = Planning(startDate = today),
        nextRunAt: Instant = fixedNextRun,
        lastRunAt: Instant? = null,
        externalMetadata: Map<String, Any?>? = null,
        flowConfiguration: JsonNode? = null,
    ) = ScheduledPrompt(
        metadata = EntityMetadata(id = id),
        namespaceId = nsId,
        userId = uid,
        agentConfigId = agentConfigId,
        promptTemplateId = promptId,
        name = name,
        recurrence = recurrence,
        planning = planning,
        enabled = enabled,
        nextRunAt = nextRunAt,
        lastRunAt = lastRunAt,
        externalMetadata = externalMetadata,
        flowConfiguration = flowConfiguration,
    )

    fun dto(
        id: UUID? = null,
        name: String = "my-prompt",
        nsId: UUID? = namespaceId,
        uid: UUID? = null,
        enabled: Boolean = true,
        recurrence: RecurrenceDto = recurrenceDto(),
        planning: PlanningDto = planningDto(),
        content: String = promptContent,
        externalMetadata: Map<String, Any?>? = null,
        flowConfiguration: JsonNode? = null,
    ) = ScheduledPromptDto(
        id = id,
        namespaceId = nsId,
        userId = uid,
        agentConfigId = agentConfigId,
        promptContent = content,
        name = name,
        recurrence = recurrence,
        planning = planning,
        enabled = enabled,
        externalMetadata = externalMetadata,
        flowConfiguration = flowConfiguration,
    )

    beforeTest {
        clearAllMocks()
        every { userService.getCurrentUser() } returns adminUser()
        every { namespaceService.findById(any()) } returns Namespace(
            metadata = EntityMetadata(id = namespaceId),
            name = "test-namespace",
        )
        every { permissionService.hasPermission(any(), any(), any(), any()) } returns true
        // Default: service content helpers return the promptContent
        every { service.findByIdWithContent(any(), any()) } answers {
            val id = firstArg<UUID>()
            val withRemoved = secondArg<Boolean>()
            val found = service.findById(id, withRemoved) ?: return@answers null
            Pair(found, promptContent)
        }
        every { service.withContent(any()) } answers {
            firstArg<List<ScheduledPrompt>>().map { Pair(it, promptContent) }
        }
        // Default: createWithPrompt and updateWithPrompt delegate to service
        every { service.createWithPrompt(any(), any()) } answers {
            val entity = firstArg<ScheduledPrompt>()
            val content = secondArg<String>()
            Pair(entity.copy(promptTemplateId = promptId), content)
        }
        every { service.updateWithPrompt(any(), any()) } answers {
            val entity = firstArg<ScheduledPrompt>()
            val content = secondArg<String>()
            Pair(entity, content)
        }
    }

    // -------------------------------------------------------------------------
    // getById
    // -------------------------------------------------------------------------

    "getById returns the DTO when entity exists" {
        val id = UUID.randomUUID()
        val entity = sp(id = id)
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, promptContent)
        controller.getById(id).id shouldBe id
    }

    "getById throws 404 when entity does not exist" {
        val id = UUID.randomUUID()
        every { service.findById(id, withRemoved = true) } returns null
        every { service.findByIdWithContent(id, withRemoved = true) } returns null
        shouldThrow<ResourceNotFoundException> { controller.getById(id) }
    }

    "getById maps promptContent from service" {
        val id = UUID.randomUUID()
        val entity = sp(id = id)
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, "Custom")
        controller.getById(id).promptContent shouldBe "Custom"
    }

    // -------------------------------------------------------------------------
    // create — scope dispatch
    // -------------------------------------------------------------------------

    "create with platform scope (null, null) succeeds for admin" {
        every { service.createWithPrompt(any(), any()) } answers {
            val entity = firstArg<ScheduledPrompt>()
            Pair(entity.copy(namespaceId = null, promptTemplateId = promptId), secondArg())
        }
        controller.create(dto(nsId = null, uid = null)).namespaceId shouldBe null
    }

    "create with namespace scope delegates to service" {
        val result = controller.create(dto(name = "my-prompt"))
        result.name shouldBe "my-prompt"
        result.agentConfigId shouldBe agentConfigId
        result.promptContent shouldBe promptContent
    }

    "create with userId different from current user throws exception" {
        every { userService.getCurrentUser() } returns regularUser()
        shouldThrow<Exception> { controller.create(dto(uid = UUID.randomUUID())) }
    }

    // -------------------------------------------------------------------------
    // create — recurrence and planning round-trips
    // -------------------------------------------------------------------------

    "create round-trips recurrence fields" {
        val time = LocalTime.of(14, 30)
        val r = recurrenceDto(unit = SchedulerUnit.WEEK, days = listOf(DayOfWeek.MONDAY), timeUtc = time)
        every { service.createWithPrompt(any(), any()) } answers {
            val entity = firstArg<ScheduledPrompt>()
            Pair(entity.copy(promptTemplateId = promptId), secondArg())
        }
        val result = controller.create(dto(recurrence = r))
        result.recurrence.unit shouldBe SchedulerUnit.WEEK
        result.recurrence.days shouldBe listOf(DayOfWeek.MONDAY)
        result.recurrence.timeUtc shouldBe time
    }

    "create round-trips planning ON_DATE" {
        val endDate = today.plusMonths(1)
        val p = planningDto(endType = SchedulerEndType.ON_DATE, endDate = endDate)
        every { service.createWithPrompt(any(), any()) } answers {
            val entity = firstArg<ScheduledPrompt>()
            Pair(entity.copy(promptTemplateId = promptId), secondArg())
        }
        val result = controller.create(dto(planning = p))
        result.planning.endType shouldBe SchedulerEndType.ON_DATE
        result.planning.endDate shouldBe endDate
    }

    "create round-trips planning OCCURRENCES" {
        val p = planningDto(endType = SchedulerEndType.OCCURRENCES, maxOccurrenceCount = 5)
        every { service.createWithPrompt(any(), any()) } answers {
            val entity = firstArg<ScheduledPrompt>()
            Pair(entity.copy(promptTemplateId = promptId), secondArg())
        }
        val result = controller.create(dto(planning = p))
        result.planning.endType shouldBe SchedulerEndType.OCCURRENCES
        result.planning.maxOccurrenceCount shouldBe 5
    }

    // -------------------------------------------------------------------------
    // create — planning cross-field validation (delegated to service)
    // -------------------------------------------------------------------------

    "create propagates BadRequestException from service for ON_DATE without endDate" {
        every { service.createWithPrompt(any(), any()) } throws BadRequestException("endDate is required when endType is ON_DATE")
        shouldThrow<BadRequestException> {
            controller.create(dto(planning = planningDto(endType = SchedulerEndType.ON_DATE, endDate = null)))
        }
    }

    "create propagates BadRequestException from service for OCCURRENCES without count" {
        every { service.createWithPrompt(any(), any()) } throws BadRequestException("maxOccurrenceCount is required when endType is OCCURRENCES")
        shouldThrow<BadRequestException> {
            controller.create(dto(planning = planningDto(endType = SchedulerEndType.OCCURRENCES, maxOccurrenceCount = null)))
        }
    }

    // -------------------------------------------------------------------------
    // create — prompt lifecycle (delegated to service)
    // -------------------------------------------------------------------------

    "create delegates to service.createWithPrompt with promptContent" {
        controller.create(dto(content = "Run the daily report"))
        verify { service.createWithPrompt(any(), "Run the daily report") }
    }

    // -------------------------------------------------------------------------
    // update
    // -------------------------------------------------------------------------

    "update applies mutable changes" {
        val id = UUID.randomUUID()
        val existing = sp(id = id, name = "old")
        every { service.findById(id) } returns existing
        every { service.updateWithPrompt(any(), any()) } answers {
            val entity = firstArg<ScheduledPrompt>()
            Pair(entity, secondArg())
        }
        val result = controller.update(id, dto(id = id, name = "new", enabled = false))
        result.name shouldBe "new"
        result.enabled shouldBe false
    }

    "update throws 404 when entity does not exist" {
        val id = UUID.randomUUID()
        every { service.findById(id) } returns null
        shouldThrow<ResourceNotFoundException> { controller.update(id, dto()) }
    }

    "update preserves immutable fields (namespaceId, agentConfigId)" {
        val id = UUID.randomUUID()
        val existing = sp(id = id, nsId = namespaceId)
        every { service.findById(id) } returns existing
        every { service.updateWithPrompt(any(), any()) } answers {
            val entity = firstArg<ScheduledPrompt>()
            Pair(entity, secondArg())
        }
        val result = controller.update(id, dto(id = id, nsId = UUID.randomUUID()))
        result.namespaceId shouldBe namespaceId
        result.agentConfigId shouldBe agentConfigId
    }

    // -------------------------------------------------------------------------
    // update — planning validation (propagated from service)
    // -------------------------------------------------------------------------

    "update propagates BadRequestException from service for ON_DATE without endDate" {
        val id = UUID.randomUUID()
        every { service.findById(id) } returns sp(id = id)
        every { service.updateWithPrompt(any(), any()) } throws BadRequestException("endDate is required when endType is ON_DATE")
        shouldThrow<BadRequestException> {
            controller.update(id, dto(planning = planningDto(endType = SchedulerEndType.ON_DATE, endDate = null)))
        }
    }

    "update propagates BadRequestException from service for OCCURRENCES without count" {
        val id = UUID.randomUUID()
        every { service.findById(id) } returns sp(id = id)
        every { service.updateWithPrompt(any(), any()) } throws BadRequestException("maxOccurrenceCount is required when endType is OCCURRENCES")
        shouldThrow<BadRequestException> {
            controller.update(id, dto(planning = planningDto(endType = SchedulerEndType.OCCURRENCES, maxOccurrenceCount = null)))
        }
    }

    // -------------------------------------------------------------------------
    // update — prompt lifecycle (delegated to service)
    // -------------------------------------------------------------------------

    "update delegates to service.updateWithPrompt with promptContent" {
        val id = UUID.randomUUID()
        val existing = sp(id = id, name = "my-prompt")
        every { service.findById(id) } returns existing
        every { service.updateWithPrompt(any(), any()) } answers { Pair(firstArg(), secondArg()) }
        controller.update(id, dto(id = id, content = "Updated prompt content"))
        verify { service.updateWithPrompt(any(), "Updated prompt content") }
    }

    // -------------------------------------------------------------------------
    // delete
    // -------------------------------------------------------------------------

    "delete calls service.deleteWithPrompt when entity exists" {
        val id = UUID.randomUUID()
        every { service.findById(id) } returns sp(id = id)
        every { service.deleteWithPrompt(id) } returns true
        controller.delete(id)
        verify { service.deleteWithPrompt(id) }
    }

    "delete throws 404 when entity does not exist" {
        val id = UUID.randomUUID()
        every { service.findById(id) } returns null
        shouldThrow<ResourceNotFoundException> { controller.delete(id) }
    }

    // -------------------------------------------------------------------------
    // enable / disable
    // -------------------------------------------------------------------------

    "disable flips enabled from true to false" {
        val id = UUID.randomUUID()
        val existing = sp(id = id, enabled = true)
        val disabled = existing.copy(enabled = false)
        every { service.findById(id) } returns existing
        every { service.disable(id) } returns disabled
        every { service.findByIdWithContent(disabled.id) } returns Pair(disabled, promptContent)
        controller.disable(id).enabled shouldBe false
    }

    "enable flips enabled from false to true" {
        val id = UUID.randomUUID()
        val existing = sp(id = id, enabled = false)
        val enabled = existing.copy(enabled = true)
        every { service.findById(id) } returns existing
        every { service.enable(id) } returns enabled
        every { service.findByIdWithContent(enabled.id) } returns Pair(enabled, promptContent)
        controller.enable(id).enabled shouldBe true
    }

    "enable throws 404 when entity does not exist" {
        val id = UUID.randomUUID()
        every { service.findById(id) } returns null
        shouldThrow<ResourceNotFoundException> { controller.enable(id) }
    }

    "disable throws 404 when entity does not exist" {
        val id = UUID.randomUUID()
        every { service.findById(id) } returns null
        shouldThrow<ResourceNotFoundException> { controller.disable(id) }
    }

    // -------------------------------------------------------------------------
    // toDto mapping
    // -------------------------------------------------------------------------

    "toDto maps all recurrence and planning fields" {
        val id = UUID.randomUUID()
        val time = LocalTime.of(9, 0)
        val r = Recurrence(unit = SchedulerUnit.MONTH, days = listOf(DayOfWeek.FRIDAY), timeUtc = time)
        val p = Planning(startDate = today, endType = SchedulerEndType.NEVER)
        val entity = sp(id = id, recurrence = r, planning = p)
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, promptContent)
        val result = controller.getById(id)
        result.recurrence.unit shouldBe SchedulerUnit.MONTH
        result.recurrence.days shouldBe listOf(DayOfWeek.FRIDAY)
        result.recurrence.timeUtc shouldBe time
        result.planning.endType shouldBe SchedulerEndType.NEVER
    }

    "toDto maps namespaceId and userId" {
        val id = UUID.randomUUID()
        val uid = UUID.randomUUID()
        val entity = sp(id = id, nsId = namespaceId, uid = uid)
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, promptContent)
        val result = controller.getById(id)
        result.namespaceId shouldBe namespaceId
        result.userId shouldBe uid
    }

    "toDto maps agentConfigId and promptContent" {
        val id = UUID.randomUUID()
        val entity = sp(id = id)
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, promptContent)
        val result = controller.getById(id)
        result.agentConfigId shouldBe agentConfigId
        result.promptContent shouldBe promptContent
    }

    "toDto maps nextRunAt" {
        val id = UUID.randomUUID()
        val entity = sp(id = id, nextRunAt = fixedNextRun)
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, promptContent)
        controller.getById(id).nextRunAt shouldBe fixedNextRun
    }

    "toDto maps lastRunAt when set" {
        val id = UUID.randomUUID()
        val lastRun = Instant.parse("2025-12-31T08:00:00Z")
        val entity = sp(id = id, lastRunAt = lastRun)
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, promptContent)
        controller.getById(id).lastRunAt shouldBe lastRun
    }

    "toDto maps removed as false for active entity" {
        val id = UUID.randomUUID()
        val entity = sp(id = id)
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, promptContent)
        controller.getById(id).removed shouldBe false
    }

    "toDto maps removed as true for soft-deleted entity" {
        val id = UUID.randomUUID()
        val entity = sp(id = id).let { it.copy(metadata = it.metadata.copy(removed = true)) }
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, promptContent)
        controller.getById(id).removed shouldBe true
    }

    "toDto maps lastRunAt as null when not yet run" {
        val id = UUID.randomUUID()
        val entity = sp(id = id, lastRunAt = null)
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, promptContent)
        controller.getById(id).lastRunAt shouldBe null
    }

    // -------------------------------------------------------------------------
    // Authorization — namespace ADMIN (non-super-admin) can update/toggle/delete
    //
    // Note: @PreAuthorize is not evaluated in unit tests (no Spring Security context).
    // These cases verify that the controller's own authorization logic (scope dispatch,
    // permissionService.hasPermission calls) works correctly for non-admin users.
    // The transitive permission path (Namespace.ADMIN → ScheduledPrompt.WRITE) is
    // exercised by the integration test suite.
    // -------------------------------------------------------------------------

    "update succeeds for non-admin user — controller delegates to service" {
        every { userService.getCurrentUser() } returns regularUser()
        every { permissionService.hasPermission(any(), any(), any(), any()) } returns true
        val id = UUID.randomUUID()
        val existing = sp(id = id, name = "old")
        every { service.findById(id) } returns existing
        every { service.updateWithPrompt(any(), any()) } answers { Pair(firstArg(), secondArg()) }
        val result = controller.update(id, dto(id = id, name = "new"))
        result.name shouldBe "new"
    }

    "disable succeeds for non-admin user — controller delegates to service" {
        every { userService.getCurrentUser() } returns regularUser()
        every { permissionService.hasPermission(any(), any(), any(), any()) } returns true
        val id = UUID.randomUUID()
        val existing = sp(id = id, enabled = true)
        val disabled = existing.copy(enabled = false)
        every { service.findById(id) } returns existing
        every { service.disable(id) } returns disabled
        every { service.findByIdWithContent(disabled.id) } returns Pair(disabled, promptContent)
        controller.disable(id).enabled shouldBe false
    }

    "delete succeeds for non-admin user — controller delegates to service" {
        every { userService.getCurrentUser() } returns regularUser()
        every { permissionService.hasPermission(any(), any(), any(), any()) } returns true
        val id = UUID.randomUUID()
        every { service.findById(id) } returns sp(id = id)
        every { service.deleteWithPrompt(id) } returns true
        controller.delete(id)
        verify { service.deleteWithPrompt(id) }
    }

    // -------------------------------------------------------------------------
    // externalMetadata — create, toDto, update merge
    // -------------------------------------------------------------------------

    "create propagates externalMetadata from DTO to domain entity" {
        val incoming = mapOf("isStandard" to true, "source" to "integration")
        var capturedEntity: ScheduledPrompt? = null
        every { service.createWithPrompt(any(), any()) } answers {
            capturedEntity = firstArg()
            Pair(firstArg<ScheduledPrompt>().copy(promptTemplateId = promptId), secondArg())
        }
        controller.create(dto(externalMetadata = incoming))
        capturedEntity?.externalMetadata shouldBe incoming
    }

    "toDto exposes externalMetadata from domain entity" {
        val metadata = mapOf("isStandard" to false, "owner" to "team-a")
        val id = UUID.randomUUID()
        val entity = sp(id = id, externalMetadata = metadata)
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, promptContent)
        controller.getById(id).externalMetadata shouldBe metadata
    }

    "toDto exposes null externalMetadata when domain has none" {
        val id = UUID.randomUUID()
        val entity = sp(id = id, externalMetadata = null)
        every { service.findById(id, withRemoved = true) } returns entity
        every { service.findByIdWithContent(id, withRemoved = true) } returns Pair(entity, promptContent)
        controller.getById(id).externalMetadata shouldBe null
    }

    "update with null incoming externalMetadata clears existing value" {
        val existing = mapOf("isStandard" to true)
        val id = UUID.randomUUID()
        every { service.findById(id) } returns sp(id = id, externalMetadata = existing)
        every { service.updateWithPrompt(any(), any()) } answers { Pair(firstArg(), secondArg()) }
        // dto() defaults externalMetadata to null — replaces existing with null
        val result = controller.update(id, dto(id = id))
        result.externalMetadata shouldBe null
    }

    "update with non-null incoming externalMetadata replaces existing" {
        val existingMetadata = mapOf("isStandard" to true, "owner" to "team-a")
        val incomingMetadata = mapOf("isStandard" to false, "region" to "eu")
        val id = UUID.randomUUID()
        every { service.findById(id) } returns sp(id = id, externalMetadata = existingMetadata)
        every { service.updateWithPrompt(any(), any()) } answers { Pair(firstArg(), secondArg()) }
        val result = controller.update(id, dto(id = id, externalMetadata = incomingMetadata))
        // direct replacement — existing keys not preserved
        result.externalMetadata shouldBe incomingMetadata
    }

    "update with non-null incoming externalMetadata and no existing produces the incoming map" {
        val incomingMetadata = mapOf("isStandard" to true)
        val id = UUID.randomUUID()
        every { service.findById(id) } returns sp(id = id, externalMetadata = null)
        every { service.updateWithPrompt(any(), any()) } answers { Pair(firstArg(), secondArg()) }
        val result = controller.update(id, dto(id = id, externalMetadata = incomingMetadata))
        result.externalMetadata shouldBe incomingMetadata
    }

    // -------------------------------------------------------------------------
    // flowConfiguration — opaque JSON, passed through; replaced as a whole on update
    // -------------------------------------------------------------------------

    val flowConfiguration = ObjectMapper().readTree(
        """{"search": {"tool": "searchAgentUsers", "params": {"agentConfigId": "abc"}}, "act": {"agentName": "Caretaker"}}""",
    )

    "create hands the flowConfiguration to the service as is, and an explicit JSON null counts as none" {
        val captured = mutableListOf<ScheduledPrompt>()
        every { service.createWithPrompt(any(), any()) } answers {
            captured += firstArg<ScheduledPrompt>()
            Pair(firstArg<ScheduledPrompt>().copy(promptTemplateId = promptId), secondArg())
        }

        val exposed = controller.create(dto(flowConfiguration = flowConfiguration)).flowConfiguration
        controller.create(dto(flowConfiguration = NullNode.instance))

        captured[0].flowConfiguration shouldBe flowConfiguration
        exposed shouldBe flowConfiguration
        captured[1].flowConfiguration shouldBe null
    }

    "update with a null flowConfiguration clears the existing one" {
        val id = UUID.randomUUID()
        every { service.findById(id) } returns sp(id = id, flowConfiguration = flowConfiguration)
        every { service.updateWithPrompt(any(), any()) } answers { Pair(firstArg(), secondArg()) }

        controller.update(id, dto(id = id)).flowConfiguration shouldBe null
    }

    // -------------------------------------------------------------------------
    // generate — authorized like /effective, then delegated
    // -------------------------------------------------------------------------

    "generate delegates to the generation service with the authorized namespace and the caller" {
        val request = ScheduledPromptGenerationRequest(namespaceId = namespaceId, description = "weekly check")
        val expected = ScheduledPromptGenerationResult(scheduledPrompt = null, warnings = listOf("w"))
        coEvery { generationService.generate(namespaceId, userId, request) } returns expected

        controller.generate(request) shouldBe expected

        coVerify(exactly = 1) { generationService.generate(namespaceId, userId, request) }
    }

    "generate is refused without Namespace READ, before any generation" {
        every { userService.getCurrentUser() } returns regularUser()
        every { permissionService.hasPermission(any(), any(), any(), any()) } returns false
        val request = ScheduledPromptGenerationRequest(namespaceId = namespaceId, description = "weekly check")

        shouldThrow<AccessDeniedException> { controller.generate(request) }

        coVerify(exactly = 0) { generationService.generate(any(), any(), any()) }
    }

    "generate requires WRITE on the namespace: Namespace READ alone is refused, before any generation" {
        every { userService.getCurrentUser() } returns regularUser()
        every { permissionService.hasPermission(any(), any(), any(), Action.READ) } returns true
        every { permissionService.hasPermission(any(), any(), any(), Action.WRITE) } returns false
        val request = ScheduledPromptGenerationRequest(namespaceId = namespaceId, description = "weekly check")

        shouldThrow<AccessDeniedException> { controller.generate(request) }

        coVerify(exactly = 0) { generationService.generate(any(), any(), any()) }
    }

    // -------------------------------------------------------------------------
    // runTest — authorized like generate (Namespace WRITE), then delegated
    // -------------------------------------------------------------------------

    fun testRunRequest(name: String? = "weekly check", maxCases: Int? = null) =
        io.whozoss.agentos.sdk.api.scheduledPrompt.ScheduledPromptTestRunRequest(
            namespaceId = namespaceId,
            agentConfigId = agentConfigId,
            promptContent = "Review this item.",
            flowConfiguration = ObjectMapper().readTree("""{"search": {"tool": "SearchItems"}, "act": {"agentName": "Reporter"}}"""),
            name = name,
            maxCases = maxCases,
        )

    "runTest delegates to the test run service with the authorized namespace and the caller" {
        val caseId = UUID.randomUUID()
        val captured = slot<io.whozoss.agentos.workflow.LoopTestRunRequest>()
        val request = testRunRequest()
        coEvery { loopTestRunService.run(capture(captured)) } returns
            io.whozoss.agentos.workflow.LoopTestRunResult(
                caseId = caseId,
                outcome = io.whozoss.agentos.workflow.LoopRunOutcome.Aborted("search tool missing"),
            )

        val result = controller.runTest(request)

        result.caseId shouldBe caseId
        result.completed shouldBe false
        result.warnings shouldBe listOf("search tool missing")
        captured.captured.namespaceId shouldBe namespaceId
        captured.captured.callerUserId shouldBe userId
        captured.captured.agentConfigId shouldBe agentConfigId
        captured.captured.promptContent shouldBe "Review this item."
        captured.captured.flowConfiguration shouldBe request.flowConfiguration
        captured.captured.name shouldBe "weekly check"
        // absent: the service applies the default, the controller passes nothing
        captured.captured.maxCases shouldBe null
    }

    "runTest passes maxCases to the test run service, and reports a completed run as completed" {
        val caseId = UUID.randomUUID()
        val captured = slot<io.whozoss.agentos.workflow.LoopTestRunRequest>()
        coEvery { loopTestRunService.run(capture(captured)) } returns
            io.whozoss.agentos.workflow.LoopTestRunResult(
                caseId = caseId,
                outcome =
                    io.whozoss.agentos.workflow.LoopRunOutcome.Completed(
                        searchTool = "SearchItems",
                        returned = 0,
                        pages = 1,
                        totalCount = 0,
                        searchStop = io.whozoss.agentos.workflow.SearchStop.EXHAUSTED,
                        duplicates = 0,
                        startedCaseIds = emptyList(),
                        noAgentAccess = 0,
                        failed = 0,
                        overLimit = 0,
                        maxItems = 50,
                        maxPages = 20,
                        targetAgent = "Reporter",
                        interrupted = false,
                        caseLimit = 3,
                    ),
            )

        val result = controller.runTest(testRunRequest(maxCases = 3))

        result.caseId shouldBe caseId
        result.completed shouldBe true
        result.warnings shouldBe emptyList()
        captured.captured.maxCases shouldBe 3
    }

    "runTest is refused without Namespace READ, before any run" {
        every { userService.getCurrentUser() } returns regularUser()
        every { permissionService.hasPermission(any(), any(), any(), any()) } returns false

        shouldThrow<AccessDeniedException> { controller.runTest(testRunRequest()) }

        coVerify(exactly = 0) { loopTestRunService.run(any()) }
    }

    "runTest requires WRITE on the namespace: Namespace READ alone is refused, before any run" {
        every { userService.getCurrentUser() } returns regularUser()
        every { permissionService.hasPermission(any(), any(), any(), Action.READ) } returns true
        every { permissionService.hasPermission(any(), any(), any(), Action.WRITE) } returns false

        shouldThrow<AccessDeniedException> { controller.runTest(testRunRequest()) }

        coVerify(exactly = 0) { loopTestRunService.run(any()) }
    }
})
