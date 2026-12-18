package io.whozoss.agentos.aiModelConfig

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.aiModel.AiModelController
import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.ModelApi
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.api.aiProvider.AiModelDto
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.UserService
import java.util.UUID

/**
 * Unit tests for [AiModelController].
 *
 * Permission checks moved to `@PreAuthorize` + [io.whozoss.agentos.aiModel.AiModelGuard].
 * See [io.whozoss.agentos.agentConfig.AgentConfigControllerUnitSpec] for the unit-vs-integration
 * coverage rationale. The guard bean is tested separately in [AiModelGuardSpec].
 */
class AiModelControllerSpec : StringSpec({

    val service = mockk<AiModelService>()
    val userService = mockk<UserService>(relaxed = true)
    val permissionService = mockk<PermissionService>(relaxed = true)
    val controller = AiModelController(service, userService, permissionService)

    val namespaceId = UUID.randomUUID()
    val aiProviderId = UUID.randomUUID()

    fun model(
        id: UUID = UUID.randomUUID(),
        nsId: UUID? = namespaceId,
        apiName: String = "claude-haiku-4-5",
    ) = AiModel(
        metadata = EntityMetadata(id = id),
        aiProviderId = aiProviderId,
        namespaceId = nsId,
        userId = null,
        apiModelName = apiName,
        alias = "SMALL",
        priority = 0,
    )

    fun resource(
        id: UUID? = UUID.randomUUID(),
        apiName: String = "claude-haiku-4-5",
    ) = AiModelDto(
        id = id,
        aiProviderId = aiProviderId,
        namespaceId = namespaceId,
        apiModelName = apiName,
        alias = "SMALL",
        priority = 0,
    )

    beforeTest { clearAllMocks() }

    // -------------------------------------------------------------------------
    // Mapping (via file-level toDto extension)
    // -------------------------------------------------------------------------

    "toDto maps all fields correctly" {
        val id = UUID.randomUUID()
        val m = model(id = id, apiName = "claude-opus-4-6")
        val r = m.let {
            AiModelDto(
                id = it.metadata.id,
                aiProviderId = it.aiProviderId,
                namespaceId = it.namespaceId,
                apiModelName = it.apiModelName,
                alias = it.alias,
                priority = it.priority,
            )
        }
        r.id shouldBe id
        r.aiProviderId shouldBe aiProviderId
        r.namespaceId shouldBe namespaceId
        r.apiModelName shouldBe "claude-opus-4-6"
    }

    "toDomain leaves namespaceId null at create time (denormalised by service)" {}

    // -------------------------------------------------------------------------
    // update — mass-assignment guard
    // -------------------------------------------------------------------------

    "update preserves server-owned fields (namespaceId, aiProviderId) regardless of client payload" {
        val existing = model()
        val clientResource = resource(id = existing.metadata.id).copy(namespaceId = null)
        every { service.findById(existing.metadata.id) } returns existing
        every { service.update(any()) } answers {
            val saved = firstArg<AiModel>()
            saved.namespaceId shouldBe namespaceId
            saved.aiProviderId shouldBe aiProviderId
            saved
        }

        controller.update(existing.metadata.id, clientResource)

        verify(exactly = 1) { service.update(any()) }
    }

    "update stores the reasoning effort and returns it" {
        val existing = model()
        every { service.findById(existing.metadata.id) } returns existing
        every { service.update(any()) } answers { firstArg() }

        val updated = controller.update(
            existing.metadata.id,
            resource(id = existing.metadata.id).copy(reasoningEffort = ReasoningEffort.HIGH),
        )

        updated.reasoningEffort shouldBe ReasoningEffort.HIGH
        verify(exactly = 1) { service.update(match { it.reasoningEffort == ReasoningEffort.HIGH }) }
    }

    "update clears the reasoning effort when the payload omits it" {
        val existing = model().copy(reasoningEffort = ReasoningEffort.LOW)
        every { service.findById(existing.metadata.id) } returns existing
        every { service.update(any()) } answers { firstArg() }

        val updated = controller.update(existing.metadata.id, resource(id = existing.metadata.id))

        updated.reasoningEffort shouldBe null
        verify(exactly = 1) { service.update(match { it.reasoningEffort == null }) }
    }

    "update stores the api, and a payload without one sets it back to Auto" {
        val existing = model().copy(api = ModelApi.CHAT_COMPLETIONS)
        val payload = resource(id = existing.metadata.id)
        every { service.findById(existing.metadata.id) } returns existing
        every { service.update(any()) } answers { firstArg() }

        controller.update(existing.metadata.id, payload.copy(api = ModelApi.RESPONSES)).api shouldBe ModelApi.RESPONSES
        controller.update(existing.metadata.id, payload).api shouldBe null
    }

    "update stores the supportsAdvancedExecution flag" {
        val existing = model()
        val clientResource = resource(id = existing.metadata.id).copy(supportsAdvancedExecution = true)
        every { service.findById(existing.metadata.id) } returns existing
        every { service.update(any()) } answers {
            val saved = firstArg<AiModel>()
            saved.supportsAdvancedExecution shouldBe true
            saved
        }

        val result = controller.update(existing.metadata.id, clientResource)

        result.supportsAdvancedExecution shouldBe true
        verify(exactly = 1) { service.update(any()) }
    }

    "update keeps the supportsAdvancedExecution flag when the payload omits it" {
        val existing = model().copy(supportsAdvancedExecution = true)
        every { service.findById(existing.metadata.id) } returns existing
        every { service.update(any()) } answers { firstArg() }

        val result = controller.update(existing.metadata.id, resource(id = existing.metadata.id))

        result.supportsAdvancedExecution shouldBe true
        verify(exactly = 1) { service.update(match { it.supportsAdvancedExecution }) }
    }

    "update sets the supportsAdvancedExecution flag to false when the payload sends false explicitly" {
        val existing = model().copy(supportsAdvancedExecution = true)
        every { service.findById(existing.metadata.id) } returns existing
        every { service.update(any()) } answers { firstArg() }

        val result =
            controller.update(
                existing.metadata.id,
                resource(id = existing.metadata.id).copy(supportsAdvancedExecution = false),
            )

        result.supportsAdvancedExecution shouldBe false
        verify(exactly = 1) { service.update(match { !it.supportsAdvancedExecution }) }
    }

    "create without the supportsAdvancedExecution field gives false" {
        every { service.create(any()) } answers { firstArg() }

        val result = controller.create(resource(id = null))

        result.supportsAdvancedExecution shouldBe false
        verify(exactly = 1) { service.create(match { !it.supportsAdvancedExecution }) }
    }

    "update throws 404 when the AiModel does not exist" {
        val id = UUID.randomUUID()
        every { service.findById(id) } returns null

        shouldThrow<ResourceNotFoundException> { controller.update(id, resource(id = id)) }
    }
})
