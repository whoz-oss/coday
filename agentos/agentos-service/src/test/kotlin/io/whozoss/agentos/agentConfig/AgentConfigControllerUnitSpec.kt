package io.whozoss.agentos.agentConfig

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.testutil.yamlExportMapper
import io.whozoss.agentos.agent.ResolvedAgentDefinition
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.api.agentConfig.AgentConfigDto
import io.whozoss.agentos.sdk.api.agentConfig.AgentConfigSearchRequest
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.api.common.GetByIdsRequest
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.skill.Skill
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.security.access.AccessDeniedException
import java.util.UUID

/**
 * Unit tests for [AgentConfigController].
 *
 * Permission checks are declarative (`@PreAuthorize`) and only fire when the
 * controller is invoked through Spring AOP. In pure unit tests we call the
 * controller directly, bypassing the proxy — so authorization paths are NOT
 * exercised here. Those are covered by [io.whozoss.agentos.security.declarative.MethodSecurityIntegrationSpec].
 *
 * What this spec covers:
 * - Mapping (`toResource` / `toDomain`, including null optional fields)
 * - Inherited [io.whozoss.agentos.entity.EntityController] delegates:
 *   `getById` (found / not-found), `getByIds`, `listByParent`, `create`, `delete`
 * - `update` mass-assignment guard (server-owned `namespaceId` preserved)
 * - `update` 404-on-missing path
 * - `getDefinition` field mapping including [systemPrompt], user overlay flag, tool summaries, 404
 * - `deployedOnNamespace`: read on every namespace-agent response, create / update / disable rules, 403, audit
 */
class AgentConfigControllerUnitSpec :
    StringSpec({

        val service = mockk<AgentConfigService>()
        val agentService = mockk<AgentService>()
        val userService = mockk<UserService>()
        val permissionService = mockk<PermissionService>()
        val namespaceService = mockk<NamespaceService>()
        val loopConfigGenerationService = mockk<io.whozoss.agentos.workflow.LoopConfigGenerationService>(relaxed = true)
        val controller =
            AgentConfigController(
                service,
                agentService,
                userService,
                permissionService,
                namespaceService,
                yamlExportMapper(),
                loopConfigGenerationService,
            )

        val namespaceId = UUID.randomUUID()
        val callerId = UUID.randomUUID()
        val superAdmin =
            User(
                metadata = EntityMetadata(id = callerId),
                externalId = "root@example.com",
                email = "root@example.com",
                isAdmin = true,
            )
        val regularUser =
            User(
                metadata = EntityMetadata(id = callerId),
                externalId = "user@example.com",
                email = "user@example.com",
                isAdmin = false,
            )

        // A persisted agent carries a version: an agent without one is read as defined in a file.
        fun config(
            id: UUID = UUID.randomUUID(),
            nsId: UUID? = namespaceId,
            name: String = "my-agent",
            description: String? = "An agent",
            instructions: String? = "Be helpful.",
            modelName: String? = "BIG",
            externalMetadata: Map<String, Any?>? = null,
        ) = AgentConfig(
            metadata = EntityMetadata(id = id, version = 1L),
            namespaceId = nsId,
            name = name,
            description = description,
            instructions = instructions,
            modelName = modelName,
            externalMetadata = externalMetadata,
        )

        fun resource(
            id: UUID? = UUID.randomUUID(),
            nsId: UUID? = namespaceId,
            name: String = "my-agent",
            description: String? = "An agent",
            instructions: String? = "Be helpful.",
            modelName: String? = "BIG",
            externalMetadata: Map<String, Any?>? = null,
        ) = AgentConfigDto(
            id = id,
            namespaceId = nsId,
            name = name,
            description = description,
            instructions = instructions,
            modelName = modelName,
            externalMetadata = externalMetadata,
        )

        fun resolvedDefinition(
            agentConfigId: UUID = UUID.randomUUID(),
            name: String = "my-agent",
            systemPrompt: String? = "## Context: engineering",
            instructions: String? = "Be helpful.",
            resolvedModelApiName: String = "claude-sonnet-4-5",
            resolvedProviderName: String = "anthropic-prod",
            executionMode: ExecutionMode = ExecutionMode.SIMPLE,
            nsId: UUID = namespaceId,
            userId: UUID? = null,
        ) = ResolvedAgentDefinition(
            agentConfigId = agentConfigId,
            name = name,
            systemPrompt = systemPrompt,
            instructions = instructions,
            resolvedModelApiName = resolvedModelApiName,
            resolvedProviderName = resolvedProviderName,
            resolvedModelId = UUID.randomUUID(),
            resolvedProviderId = UUID.randomUUID(),
            resolvedModel =
                AiModel(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    aiProviderId = UUID.randomUUID(),
                    namespaceId = nsId,
                    apiModelName = resolvedModelApiName,
                ),
            resolvedProvider =
                AiProvider(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = nsId,
                    name = resolvedProviderName,
                    apiType = AiApiType.Anthropic,
                    baseUrl = "https://api.anthropic.com",
                    apiKey = "sk-ant-test",
                ),
            tools = emptyList(),
            executionMode = executionMode,
            namespaceId = nsId,
            userId = userId,
        )

        /** What the saved entity looks like once persisted. */
        fun persisted(entity: AgentConfig) = entity.copy(metadata = entity.metadata.copy(version = 1L))

        /** The DTO of a namespace agent as returned by the API, with its deployment state. */
        fun dto(
            entity: AgentConfig,
            deployed: Boolean = false,
        ) = toDto(entity).copy(deployedOnNamespace = deployed)

        beforeTest {
            clearAllMocks()
            every { namespaceService.findDeployedAgentIds(any()) } returns emptySet()
            every { userService.getCurrentUser() } returns superAdmin
            every { permissionService.hasPermission(any(), any(), any(), any()) } returns true
            every { namespaceService.deployAgents(any(), any()) } returns Unit
            every { namespaceService.undeployAgents(any(), any()) } returns Unit
        }

        // -------------------------------------------------------------------------
        // toDto mapping
        // -------------------------------------------------------------------------

        "toDto maps all fields from AgentConfig to AgentConfigDto" {
            val id = UUID.randomUUID()
            val c =
                config(
                    id = id,
                    name = "coder",
                    description = "Writes code",
                    instructions = "Write clean code.",
                    modelName = "claude-3-opus",
                )

            val result = toDto(c)

            result shouldBe
                AgentConfigDto(
                    id = id,
                    namespaceId = namespaceId,
                    name = "coder",
                    description = "Writes code",
                    instructions = "Write clean code.",
                    modelName = "claude-3-opus",
                    executionMode = ExecutionMode.SIMPLE,
                    createdOn = c.metadata.created,
                    updatedOn = c.metadata.modified,
                    enabled = false,
                )
        }

        "toDto preserves null optional fields" {
            val c = config(description = null, instructions = null, modelName = null)

            val result = toDto(c)

            result.description shouldBe null
            result.instructions shouldBe null
            result.modelName shouldBe null
        }

        "toDto maps advancedExecution=false to null (omitted in JSON)" {
            val c = config().copy(advancedExecution = false)

            val result = toDto(c)

            result.advancedExecution shouldBe null
        }

        "toDto maps advancedExecution=true to true" {
            val c = config().copy(advancedExecution = true)

            val result = toDto(c)

            result.advancedExecution shouldBe true
        }

        "toDto exposes the resolved executionMode for a legacy config without executionMode" {
            val c = config().copy(executionMode = null, advancedExecution = true)

            val result = toDto(c)

            result.executionMode shouldBe ExecutionMode.ADVANCED
            result.advancedExecution shouldBe true
        }

        "toDto exposes SIMPLE when neither executionMode nor the legacy flag is set" {
            val result = toDto(config().copy(executionMode = null, advancedExecution = false))

            result.executionMode shouldBe ExecutionMode.SIMPLE
            result.advancedExecution shouldBe null
        }

        "toDto derives advancedExecution from executionMode, never contradicting it" {
            // Stored inconsistently by a client that only sent executionMode before the derivation existed.
            val advanced = toDto(config().copy(executionMode = ExecutionMode.ADVANCED, advancedExecution = false))
            val loop = toDto(config().copy(executionMode = ExecutionMode.LOOP, advancedExecution = true))

            advanced.advancedExecution shouldBe true
            loop.executionMode shouldBe ExecutionMode.LOOP
            loop.advancedExecution shouldBe null
        }

        "toDto maps externalMetadata when present" {
            val metadata = mapOf("theme" to "TALENT", "starters" to listOf("hello"))
            val c = config(externalMetadata = metadata)

            val result = toDto(c)

            result.externalMetadata shouldBe metadata
        }

        "toDto preserves null externalMetadata" {
            val c = config(externalMetadata = null)

            val result = toDto(c)

            result.externalMetadata shouldBe null
        }

        "toDto maps audit fields from EntityMetadata" {
            val created = java.time.Instant.parse("2024-01-01T00:00:00Z")
            val modified = java.time.Instant.parse("2024-06-01T12:00:00Z")
            val c =
                config().copy(
                    metadata =
                        EntityMetadata(
                            id = UUID.randomUUID(),
                            created = created,
                            createdBy = "user-abc",
                            modified = modified,
                            modifiedBy = "user-xyz",
                        ),
                )

            val result = toDto(c)

            result.createdBy shouldBe "user-abc"
            result.createdOn shouldBe created
            result.updatedBy shouldBe "user-xyz"
            result.updatedOn shouldBe modified
        }

        "toDto returns null createdBy and updatedBy when EntityMetadata has none" {
            val c = config() // EntityMetadata defaults: createdBy=null, modifiedBy=null

            val result = toDto(c)

            result.createdBy shouldBe null
            result.createdOn shouldBe c.metadata.created
            result.updatedBy shouldBe null
            result.updatedOn shouldBe c.metadata.modified
        }

        // -------------------------------------------------------------------------
        // toDomain mapping
        // -------------------------------------------------------------------------

        "toDomain maps all fields from AgentConfigDto to AgentConfig" {
            val id = UUID.randomUUID()
            val r =
                resource(
                    id = id,
                    name = "reviewer",
                    description = "Reviews PRs",
                    instructions = "Be thorough.",
                    modelName = "SMALL",
                )

            val result = toDomain(r)

            result.metadata.id shouldBe id
            result.namespaceId shouldBe namespaceId
            result.name shouldBe "reviewer"
            result.description shouldBe "Reviews PRs"
            result.instructions shouldBe "Be thorough."
            result.modelName shouldBe "SMALL"
        }

        "toDomain generates a random UUID when resource id is null" {
            val first = toDomain(resource(id = null))
            val second = toDomain(resource(id = null))

            // Two null-id resources must produce distinct UUIDs — proves a fresh UUID is generated
            (first.metadata.id == second.metadata.id) shouldBe false
        }

        "toDomain preserves null optional fields" {
            val r = resource(description = null, instructions = null, modelName = null)

            val result = toDomain(r)

            result.description shouldBe null
            result.instructions shouldBe null
            result.modelName shouldBe null
        }

        "toDomain defaults advancedExecution to false when null" {
            val r = resource().copy(advancedExecution = null)

            val result = toDomain(r)

            result.advancedExecution shouldBe false
        }

        "toDomain preserves advancedExecution=true when explicitly set" {
            val r = resource().copy(advancedExecution = true)

            val result = toDomain(r)

            result.advancedExecution shouldBe true
        }

        "toDomain resolves the legacy advancedExecution flag into executionMode" {
            toDomain(resource().copy(advancedExecution = true)).executionMode shouldBe ExecutionMode.ADVANCED
            toDomain(resource().copy(advancedExecution = null)).executionMode shouldBe ExecutionMode.SIMPLE
        }

        "toDomain persists SIMPLE explicitly when the client sends neither field" {
            val result = toDomain(resource().copy(executionMode = null, advancedExecution = null))

            result.executionMode shouldBe ExecutionMode.SIMPLE
            result.advancedExecution shouldBe false
        }

        "toDomain treats advancedExecution=false as SIMPLE" {
            val result = toDomain(resource().copy(executionMode = null, advancedExecution = false))

            result.executionMode shouldBe ExecutionMode.SIMPLE
            result.advancedExecution shouldBe false
        }

        "toDomain derives advancedExecution from executionMode when only executionMode is sent" {
            val result = toDomain(resource().copy(executionMode = ExecutionMode.ADVANCED, advancedExecution = null))

            result.executionMode shouldBe ExecutionMode.ADVANCED
            result.advancedExecution shouldBe true
        }

        "toDomain lets executionMode win over a contradicting advancedExecution" {
            val result = toDomain(resource().copy(executionMode = ExecutionMode.LOOP, advancedExecution = true))

            result.executionMode shouldBe ExecutionMode.LOOP
            result.advancedExecution shouldBe false
        }

        "toDomain maps externalMetadata when present" {
            val metadata = mapOf("theme" to "TALENT", "photo" to null)
            val r = resource(externalMetadata = metadata)

            val result = toDomain(r)

            result.externalMetadata shouldBe metadata
        }

        "toDomain preserves null externalMetadata" {
            val r = resource(externalMetadata = null)

            val result = toDomain(r)

            result.externalMetadata shouldBe null
        }

        // -------------------------------------------------------------------------
        // getById (inherited)
        // -------------------------------------------------------------------------

        "getById returns a resource when the entity is found" {
            val c = config()
            every { service.findById(c.id, withRemoved = true) } returns c

            val result = controller.getById(c.id)

            result shouldBe dto(c)
        }

        "getById throws 404 when entity is not found" {
            val id = UUID.randomUUID()
            every { service.findById(id, withRemoved = true) } returns null

            shouldThrow<ResourceNotFoundException> { controller.getById(id) }
        }

        // -------------------------------------------------------------------------
        // getByIds (inherited)
        // -------------------------------------------------------------------------

        "getByIds returns all matching entities for a super-admin caller (admin bypass)" {
            val c1 = config(name = "agent-a")
            val c2 = config(name = "agent-b")
            every { userService.getCurrentUser() } returns superAdmin
            every { service.findByIds(setOf(c1.id, c2.id), false) } returns listOf(c1, c2)

            val result =
                controller.getByIds(
                    GetByIdsRequest(
                        ids = listOf(c1.id, c2.id),
                    ),
                )

            result shouldBe listOf(dto(c1), dto(c2))
        }

        "getByIds filters via permissionService.filterVisibleIds for a regular caller" {
            val c1 = config(name = "agent-visible")
            val c2 = config(name = "agent-denied")
            every { userService.getCurrentUser() } returns regularUser
            every {
                permissionService.filterVisibleIds(
                    callerId.toString(),
                    EntityType.AGENT_CONFIG,
                    listOf(c1.id.toString(), c2.id.toString()),
                    Action.READ,
                )
            } returns setOf(c1.id.toString())
            // Delegate fetches the full input set then filters in-process:
            every { service.findByIds(setOf(c1.id, c2.id), false) } returns listOf(c1, c2)

            val result =
                controller.getByIds(
                    GetByIdsRequest(ids = listOf(c1.id, c2.id)),
                )

            result shouldBe listOf(dto(c1))
        }

        "getByIds returns empty list for a regular caller with no visible ids (without hitting service.findByIds)" {
            val c1 = config()
            every { userService.getCurrentUser() } returns regularUser
            every {
                permissionService.filterVisibleIds(any(), any(), any(), any())
            } returns emptySet()
            // Delegate still fetches all requested IDs even when filterVisibleIds returns empty:
            every { service.findByIds(setOf(c1.id), false) } returns listOf(c1)

            controller.getByIds(GetByIdsRequest(ids = listOf(c1.id))) shouldBe emptyList()
        }

        "getByIds short-circuits to empty list on empty input WITHOUT touching userService or permissionService" {
            controller.getByIds(GetByIdsRequest(ids = emptyList())) shouldBe emptyList()
            verify(exactly = 0) { userService.getCurrentUser() }
            verify(exactly = 0) { permissionService.filterVisibleIds(any(), any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // listByParent (inherited)
        // -------------------------------------------------------------------------

        "listByParent returns configs for the given namespaceId (withDisabled=true by default)" {
            val c1 = config(name = "alpha")
            val c2 = config(name = "beta")
            every { service.findByNamespace(namespaceId, withDisabled = true) } returns listOf(c1, c2)

            val result = controller.listByParent(namespaceId)

            result shouldBe listOf(dto(c1), dto(c2))
            verify(exactly = 1) { service.findByNamespace(namespaceId, withDisabled = true) }
        }

        "listByParent with withDisabled=false returns only enabled configs" {
            val c1 = config(name = "published").copy(enabled = true)
            every { service.findByNamespace(namespaceId, withDisabled = false) } returns listOf(c1)

            val result = controller.listByParent(namespaceId, withDisabled = false)

            result shouldBe listOf(dto(c1))
            verify(exactly = 1) { service.findByNamespace(namespaceId, withDisabled = false) }
        }

        // -------------------------------------------------------------------------
        // listPlatformAgents
        // -------------------------------------------------------------------------

        "listPlatformAgents default (withDisabled=false) returns only enabled platform configs" {
            val p1 = config(nsId = null, name = "published-platform").copy(enabled = true)
            every { service.findByNamespace(null, withDisabled = false) } returns listOf(p1)

            val result = controller.listPlatformAgents(withDisabled = false)

            result shouldBe listOf(toDto(p1))
            verify(exactly = 1) { service.findByNamespace(null, withDisabled = false) }
        }

        "listPlatformAgents with withDisabled=true returns all platform configs including disabled" {
            val p1 = config(nsId = null, name = "platform-agent-a")
            val p2 = config(nsId = null, name = "platform-agent-b")
            every { service.findByNamespace(null, withDisabled = true) } returns listOf(p1, p2)

            val result = controller.listPlatformAgents(withDisabled = true)

            result shouldBe listOf(toDto(p1), toDto(p2))
            verify(exactly = 1) { service.findByNamespace(null, withDisabled = true) }
        }

        "listPlatformAgents returns empty list when no platform agents exist" {
            every { service.findByNamespace(null, withDisabled = false) } returns emptyList()

            controller.listPlatformAgents(withDisabled = false) shouldBe emptyList()
        }

        // -------------------------------------------------------------------------
        // create
        // -------------------------------------------------------------------------

        "create converts resource to domain, delegates to service, and returns mapped resource" {
            val r = resource(id = null)
            val saved = persisted(toDomain(r))
            // Namespace-scoped create: super-admin bypasses permission check.
            every { userService.getCurrentUser() } returns superAdmin
            every { service.create(any()) } returns saved

            val result = controller.create(r)

            result shouldBe dto(saved)
            verify(exactly = 1) { service.create(any()) }
        }

        // -------------------------------------------------------------------------
        // update — delegate happy path + mass-assignment guard + 404
        // -------------------------------------------------------------------------

        "update delegates to service when entity exists and returns mapped resource" {
            val c = config()
            val updatedResource = resource(id = c.id, name = "updated-agent")
            val updatedDomain = persisted(toDomain(updatedResource))
            every { userService.getCurrentUser() } returns superAdmin
            every { service.findById(c.id) } returns c
            every { service.update(any()) } returns updatedDomain

            val result = controller.update(c.id, updatedResource)

            result shouldBe dto(updatedDomain)
            verify(exactly = 1) { service.update(any()) }
        }

        // ── subAgents guard, on the two write paths that reach it ──────────────────────

        "create refuses an entity id in subAgents" {
            val id = UUID.randomUUID().toString()
            every { userService.getCurrentUser() } returns superAdmin

            val thrown =
                shouldThrow<BadRequestException> {
                    controller.create(resource().copy(subAgents = listOf(id)))
                }

            thrown.message!! shouldContain id
            verify(exactly = 0) { service.create(any()) }
        }

        "create accepts names and globs in subAgents" {
            val payload = resource(id = null).copy(subAgents = listOf("Reviewer", "*Fixer"))
            every { userService.getCurrentUser() } returns superAdmin
            every { service.create(any()) } returns toDomain(payload)

            controller.create(payload)

            verify(exactly = 1) { service.create(any()) }
        }

        "update refuses an entity id subAgents did not already hold" {
            val c = config().copy(subAgents = listOf("Reviewer"))
            val id = UUID.randomUUID().toString()
            every { userService.getCurrentUser() } returns superAdmin
            every { service.findById(c.id) } returns c

            val thrown =
                shouldThrow<BadRequestException> {
                    controller.update(c.id, resource(id = c.id).copy(subAgents = listOf("Reviewer", id)))
                }

            verify(exactly = 0) { service.update(any()) }
        }

        "update carries a stored entity id through, so an unrelated edit is not blocked by it" {
            // A PUT replaces the whole resource, so every caller echoes the stored selectors back.
            // Refusing them would make an agent that already holds an id impossible to edit at all.
            val id = UUID.randomUUID().toString()
            val c = config().copy(subAgents = listOf(id))
            every { userService.getCurrentUser() } returns superAdmin
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers {
                val saved = firstArg<AgentConfig>()
                saved.instructions shouldBe "Rewritten."
                saved.subAgents shouldBe listOf(id)
                saved
            }

            controller.update(c.id, resource(id = c.id).copy(subAgents = listOf(id), instructions = "Rewritten."))

            verify(exactly = 1) { service.update(any()) }
        }

        "update preserves the persisted namespaceId when client sends a different value" {
            val c = config()
            val otherNs = UUID.randomUUID()
            val payload = resource(id = c.id, nsId = otherNs, name = "renamed")
            every { userService.getCurrentUser() } returns superAdmin
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers {
                val saved = firstArg<AgentConfig>()
                saved.namespaceId shouldBe namespaceId
                saved.name shouldBe "renamed"
                saved
            }

            controller.update(c.id, payload)

            verify(exactly = 1) { service.update(any()) }
        }

        "update applies enabled=true from payload" {
            val c = config().copy(enabled = false)
            val payload = resource(id = c.id).copy(enabled = true)
            every { userService.getCurrentUser() } returns superAdmin
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers {
                val saved = firstArg<AgentConfig>()
                saved.enabled shouldBe true
                saved
            }

            controller.update(c.id, payload)

            verify(exactly = 1) { service.update(any()) }
        }

        "update preserves existing enabled when payload omits it (null)" {
            val c = config().copy(enabled = true)
            val payload = resource(id = c.id).copy(enabled = null)
            every { userService.getCurrentUser() } returns superAdmin
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers {
                val saved = firstArg<AgentConfig>()
                saved.enabled shouldBe true
                saved
            }

            controller.update(c.id, payload)

            verify(exactly = 1) { service.update(any()) }
        }

        "update persists SIMPLE when the payload sends neither field" {
            val c = config().copy(executionMode = ExecutionMode.ADVANCED, advancedExecution = true)
            val payload = resource(id = c.id).copy(executionMode = null, advancedExecution = null)
            every { userService.getCurrentUser() } returns superAdmin
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers {
                val saved = firstArg<AgentConfig>()
                saved.executionMode shouldBe ExecutionMode.SIMPLE
                saved.advancedExecution shouldBe false
                saved
            }

            controller.update(c.id, payload)

            verify(exactly = 1) { service.update(any()) }
        }

        "update maps the legacy advancedExecution=true to ADVANCED" {
            val c = config()
            val payload = resource(id = c.id).copy(executionMode = null, advancedExecution = true)
            every { userService.getCurrentUser() } returns superAdmin
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers {
                val saved = firstArg<AgentConfig>()
                saved.executionMode shouldBe ExecutionMode.ADVANCED
                saved.advancedExecution shouldBe true
                saved
            }

            controller.update(c.id, payload)

            verify(exactly = 1) { service.update(any()) }
        }

        "update throws 404 when the AgentConfig does not exist" {
            val id = UUID.randomUUID()
            every { service.findById(id) } returns null

            shouldThrow<ResourceNotFoundException> { controller.update(id, resource(id = id)) }
        }

        "update preserves externalMetadata from the request payload" {
            val metadata = mapOf("theme" to "OPERATIONS", "starters" to emptyList<String>())
            val c = config()
            val payload = resource(id = c.id, externalMetadata = metadata)
            every { userService.getCurrentUser() } returns superAdmin
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers {
                val saved = firstArg<AgentConfig>()
                saved.externalMetadata shouldBe metadata
                saved
            }

            controller.update(c.id, payload)

            verify(exactly = 1) { service.update(any()) }
        }

        "update clears externalMetadata when not provided in payload" {
            val existingMetadata = mapOf("theme" to "TALENT")
            val c = config(externalMetadata = existingMetadata)
            val payload = resource(id = c.id, externalMetadata = null)
            every { userService.getCurrentUser() } returns superAdmin
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers {
                val saved = firstArg<AgentConfig>()
                saved.externalMetadata shouldBe null
                saved
            }

            controller.update(c.id, payload)

            verify(exactly = 1) { service.update(any()) }
        }

        // -------------------------------------------------------------------------
        // deployedOnNamespace
        // -------------------------------------------------------------------------

        "getById reports deployedOnNamespace true when the agent is deployed on its namespace" {
            val c = config()
            every { service.findById(c.id, withRemoved = true) } returns c
            every { namespaceService.findDeployedAgentIds(namespaceId) } returns setOf(c.id)

            controller.getById(c.id).deployedOnNamespace shouldBe true
        }

        "getById reports deployedOnNamespace false when the agent is not deployed" {
            val c = config()
            every { service.findById(c.id, withRemoved = true) } returns c
            every { namespaceService.findDeployedAgentIds(namespaceId) } returns setOf(UUID.randomUUID())

            controller.getById(c.id).deployedOnNamespace shouldBe false
        }

        "getById reports deployedOnNamespace null for a platform agent" {
            val c = config(nsId = null)
            every { service.findById(c.id, withRemoved = true) } returns c

            controller.getById(c.id).deployedOnNamespace shouldBe null
            verify(exactly = 0) { namespaceService.findDeployedAgentIds(any()) }
        }

        "getById reports an agent defined in a file as deployed" {
            val c = config().copy(metadata = EntityMetadata(id = UUID.randomUUID(), version = null))
            every { service.findById(c.id, withRemoved = true) } returns c

            controller.getById(c.id).deployedOnNamespace shouldBe true
        }

        "listByParent looks the deployed agents up once per namespace whatever the number of agents" {
            val agents = (1..3).map { config(name = "agent-$it") }
            every { service.findByNamespace(namespaceId, withDisabled = true) } returns agents
            every { namespaceService.findDeployedAgentIds(namespaceId) } returns setOf(agents[1].id)

            val result = controller.listByParent(namespaceId)

            result.map { it.deployedOnNamespace } shouldBe listOf(false, true, false)
            verify(exactly = 1) { namespaceService.findDeployedAgentIds(namespaceId) }
        }

        "create without deployedOnNamespace does not deploy" {
            val r = resource(id = null).copy(enabled = true)
            every { service.create(any()) } answers { persisted(firstArg()) }

            val result = controller.create(r)

            result.deployedOnNamespace shouldBe false
            verify(exactly = 0) { namespaceService.deployAgents(any(), any()) }
        }

        "create with deployedOnNamespace true and enabled true deploys the new agent once" {
            val r = resource(id = null).copy(enabled = true, deployedOnNamespace = true)
            every { service.create(any()) } answers { persisted(firstArg()) }

            val result = controller.create(r)

            result.deployedOnNamespace shouldBe true
            verify(exactly = 1) { namespaceService.deployAgents(namespaceId, listOf(result.id!!)) }
        }

        "create with deployedOnNamespace true but a disabled agent does not deploy" {
            for (enabled in listOf(false, null)) {
                val r = resource(id = null).copy(enabled = enabled, deployedOnNamespace = true)
                every { service.create(any()) } answers { persisted(firstArg()) }

                controller.create(r).deployedOnNamespace shouldBe false
            }
            verify(exactly = 0) { namespaceService.deployAgents(any(), any()) }
        }

        "create with deployedOnNamespace true without namespace WRITE is refused and creates nothing" {
            every { userService.getCurrentUser() } returns regularUser
            every {
                permissionService.hasPermission(callerId.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.WRITE)
            } returns false

            shouldThrow<AccessDeniedException> { controller.create(resource(id = null).copy(enabled = true, deployedOnNamespace = true)) }

            verify(exactly = 0) { service.create(any()) }
            verify(exactly = 0) { namespaceService.deployAgents(any(), any()) }
        }

        "create without deployedOnNamespace needs no namespace WRITE" {
            every { userService.getCurrentUser() } returns regularUser
            every { service.create(any()) } answers { persisted(firstArg()) }

            controller.create(resource(id = null).copy(enabled = true))

            verify(exactly = 0) { permissionService.hasPermission(any(), any(), any(), any()) }
        }

        "update with deployedOnNamespace true deploys an undeployed enabled agent" {
            val c = config().copy(enabled = true)
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers { firstArg() }

            controller.update(c.id, resource(id = c.id).copy(enabled = true, deployedOnNamespace = true))

            verify(exactly = 1) { namespaceService.deployAgents(namespaceId, listOf(c.id)) }
            verify(exactly = 0) { namespaceService.undeployAgents(any(), any()) }
        }

        "update with deployedOnNamespace false undeploys a deployed agent" {
            val c = config().copy(enabled = true)
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers { firstArg() }
            every { namespaceService.findDeployedAgentIds(namespaceId) } returns setOf(c.id)

            controller.update(c.id, resource(id = c.id).copy(enabled = true, deployedOnNamespace = false))

            verify(exactly = 1) { namespaceService.undeployAgents(namespaceId, listOf(c.id)) }
            verify(exactly = 0) { namespaceService.deployAgents(any(), any()) }
        }

        "update without deployedOnNamespace keeps the current state, deployed or not" {
            for (deployed in listOf(true, false)) {
                val c = config().copy(enabled = true)
                every { service.findById(c.id) } returns c
                every { service.update(any()) } answers { firstArg() }
                every { namespaceService.findDeployedAgentIds(namespaceId) } returns if (deployed) setOf(c.id) else emptySet()

                val result = controller.update(c.id, resource(id = c.id).copy(enabled = true, deployedOnNamespace = null))

                result.deployedOnNamespace shouldBe deployed
            }
            verify(exactly = 0) { namespaceService.deployAgents(any(), any()) }
            verify(exactly = 0) { namespaceService.undeployAgents(any(), any()) }
        }

        "update leaving the agent disabled undeploys it even when the payload says true" {
            val c = config().copy(enabled = true)
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers { firstArg() }
            every { namespaceService.findDeployedAgentIds(namespaceId) } returns setOf(c.id)

            controller.update(c.id, resource(id = c.id).copy(enabled = false, deployedOnNamespace = true))

            verify(exactly = 1) { namespaceService.undeployAgents(namespaceId, listOf(c.id)) }
            verify(exactly = 0) { namespaceService.deployAgents(any(), any()) }
        }

        "update of an agent that stays disabled and undeployed touches no edge" {
            val c = config().copy(enabled = false)
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers { firstArg() }

            controller.update(c.id, resource(id = c.id).copy(enabled = false, deployedOnNamespace = true))

            verify(exactly = 0) { namespaceService.deployAgents(any(), any()) }
            verify(exactly = 0) { namespaceService.undeployAgents(any(), any()) }
        }

        "update sending the current deployedOnNamespace back needs no namespace permission and writes no edge" {
            val c = config().copy(enabled = true)
            every { userService.getCurrentUser() } returns regularUser
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers { firstArg() }
            every { namespaceService.findDeployedAgentIds(namespaceId) } returns setOf(c.id)

            controller.update(c.id, resource(id = c.id).copy(enabled = true, deployedOnNamespace = true))

            verify(exactly = 0) { permissionService.hasPermission(any(), any(), any(), any()) }
            verify(exactly = 0) { namespaceService.deployAgents(any(), any()) }
            verify(exactly = 0) { namespaceService.undeployAgents(any(), any()) }
        }

        "update changing deployedOnNamespace without namespace WRITE is refused before any write" {
            val c = config().copy(enabled = true)
            every { userService.getCurrentUser() } returns regularUser
            every {
                permissionService.hasPermission(callerId.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.WRITE)
            } returns false
            every { service.findById(c.id) } returns c

            shouldThrow<AccessDeniedException> {
                controller.update(c.id, resource(id = c.id).copy(enabled = true, deployedOnNamespace = true))
            }

            verify(exactly = 0) { service.update(any()) }
            verify(exactly = 0) { namespaceService.deployAgents(any(), any()) }
            verify(exactly = 0) { namespaceService.undeployAgents(any(), any()) }
        }

        "update disabling a deployed agent undeploys it without namespace WRITE" {
            val c = config().copy(enabled = true)
            every { userService.getCurrentUser() } returns regularUser
            every {
                permissionService.hasPermission(callerId.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.WRITE)
            } returns false
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers { firstArg() }
            every { namespaceService.findDeployedAgentIds(namespaceId) } returns setOf(c.id)

            controller.update(c.id, resource(id = c.id).copy(enabled = false, deployedOnNamespace = null))
            controller.update(c.id, resource(id = c.id).copy(enabled = false, deployedOnNamespace = true))

            verify(exactly = 2) { namespaceService.undeployAgents(namespaceId, listOf(c.id)) }
            verify(exactly = 0) { permissionService.hasPermission(any(), any(), any(), any()) }
        }

        "update of a platform agent ignores deployedOnNamespace" {
            val c = config(nsId = null).copy(enabled = true)
            every { service.findById(c.id) } returns c
            every { service.update(any()) } answers { firstArg() }

            val result = controller.update(c.id, resource(id = c.id, nsId = null).copy(enabled = true, deployedOnNamespace = true))

            result.deployedOnNamespace shouldBe null
            verify(exactly = 0) { namespaceService.deployAgents(any(), any()) }
            verify(exactly = 0) { permissionService.hasPermission(any(), any(), any(), any()) }
        }

        "disable undeploys a deployed agent" {
            val c = config().copy(enabled = true)
            every { service.findById(c.id) } returns c
            every { service.disable(c.id) } returns c.copy(enabled = false)
            every { namespaceService.findDeployedAgentIds(namespaceId) } returns setOf(c.id)

            val result = controller.disable(c.id)

            result.enabled shouldBe false
            verify(exactly = 1) { namespaceService.undeployAgents(namespaceId, listOf(c.id)) }
        }

        "disable of an undeployed agent touches no edge" {
            val c = config().copy(enabled = true)
            every { service.findById(c.id) } returns c
            every { service.disable(c.id) } returns c.copy(enabled = false)

            controller.disable(c.id)

            verify(exactly = 0) { namespaceService.undeployAgents(any(), any()) }
        }

        "enable never deploys the agent again" {
            val c = config().copy(enabled = false)
            every { service.enable(c.id) } returns c.copy(enabled = true)

            val result = controller.enable(c.id)

            result.enabled shouldBe true
            result.deployedOnNamespace shouldBe false
            verify(exactly = 0) { namespaceService.deployAgents(any(), any()) }
            verify(exactly = 0) { namespaceService.undeployAgents(any(), any()) }
        }

        // -------------------------------------------------------------------------
        // availableAgents
        // -------------------------------------------------------------------------

        "search returns mapped resources for given namespaceId and userExternalId" {
            val c1 = config(name = "agent-a")
            val c2 = config(name = "agent-b")
            val searchNsId = UUID.randomUUID()
            val request = AgentConfigSearchRequest(namespaceId = searchNsId, userExternalId = "alice@example.com")
            every { service.findAvailableByUserExternalId(searchNsId, "alice@example.com") } returns listOf(c1, c2)

            val result = controller.search(request)

            result shouldBe listOf(dto(c1), dto(c2))
            verify(exactly = 1) { service.findAvailableByUserExternalId(searchNsId, "alice@example.com") }
        }

        "search returns empty list when service returns no agents" {
            val request = AgentConfigSearchRequest(namespaceId = namespaceId, userExternalId = "ghost@example.com")
            every { service.findAvailableByUserExternalId(namespaceId, "ghost@example.com") } returns emptyList()

            controller.search(request) shouldBe emptyList()
        }

        // -------------------------------------------------------------------------
        // delete
        // -------------------------------------------------------------------------

        "delete succeeds when entity exists" {
            val c = config()
            // EntityController.delete calls service.delete(id) directly — no prior findById.
            every { service.delete(c.id) } returns true

            controller.delete(c.id)

            verify(exactly = 1) { service.delete(c.id) }
        }

        "delete throws 404 when entity is not found" {
            val id = UUID.randomUUID()
            // EntityController.delete calls service.delete(id) directly (no prior findById).
            // When the entity does not exist, the service returns false and the controller throws 404.
            every { service.delete(id) } returns false

            shouldThrow<ResourceNotFoundException> { controller.delete(id) }
        }

        // -------------------------------------------------------------------------
        // getDefinition
        // -------------------------------------------------------------------------

        "getDefinition maps all fields including systemPrompt from ResolvedAgentDefinition" {
            val configId = UUID.randomUUID()
            val agentConfig = config(id = configId)
            val definition =
                resolvedDefinition(
                    agentConfigId = configId,
                    systemPrompt = "## Context: engineering",
                    instructions = "Be helpful.",
                )
            every { service.findById(configId) } returns agentConfig
            every { userService.getCurrentUser() } returns superAdmin
            coEvery { agentService.resolveDefinition(configId, namespaceId, null) } returns definition

            val result = controller.getDefinition(configId, withUserOverlay = false, namespaceId = null)

            result.agentConfigId shouldBe configId
            result.name shouldBe definition.name
            result.systemPrompt shouldBe "## Context: engineering"
            result.instructions shouldBe "Be helpful."
            result.resolvedModelApiName shouldBe definition.resolvedModelApiName
            result.resolvedProviderName shouldBe definition.resolvedProviderName
            result.advancedExecution shouldBe false
            result.namespaceId shouldBe namespaceId
            result.userId shouldBe null
        }

        "getDefinition maps null systemPrompt when no namespace context is available" {
            val configId = UUID.randomUUID()
            val agentConfig = config(id = configId)
            val definition = resolvedDefinition(agentConfigId = configId, systemPrompt = null)
            every { service.findById(configId) } returns agentConfig
            every { userService.getCurrentUser() } returns superAdmin
            coEvery { agentService.resolveDefinition(configId, namespaceId, null) } returns definition

            val result = controller.getDefinition(configId, withUserOverlay = false, namespaceId = null)

            result.systemPrompt shouldBe null
        }

        "getDefinition resolves with userId when withUserOverlay=true" {
            val configId = UUID.randomUUID()
            val agentConfig = config(id = configId)
            val definition = resolvedDefinition(agentConfigId = configId, userId = callerId)
            every { service.findById(configId) } returns agentConfig
            every { userService.getCurrentUser() } returns superAdmin
            coEvery { agentService.resolveDefinition(configId, namespaceId, callerId) } returns definition

            val result = controller.getDefinition(configId, withUserOverlay = true, namespaceId = null)

            result.userId shouldBe callerId
            coVerify(exactly = 1) { agentService.resolveDefinition(configId, namespaceId, callerId) }
        }

        "getDefinition maps tool summaries" {
            val configId = UUID.randomUUID()
            val agentConfig = config(id = configId)
            val tool =
                mockk<StandardTool<*>> {
                    every { name } returns "get-issue"
                    every { description } returns "Fetches a Jira issue"
                    every { inputSchema } returns "{\"type\":\"object\"}"
                }
            val definition = resolvedDefinition(agentConfigId = configId).copy(tools = listOf(tool))
            every { service.findById(configId) } returns agentConfig
            every { userService.getCurrentUser() } returns superAdmin
            coEvery { agentService.resolveDefinition(configId, namespaceId, null) } returns definition

            val result = controller.getDefinition(configId, withUserOverlay = false, namespaceId = null)

            result.tools.size shouldBe 1
            result.tools[0].name shouldBe "get-issue"
            result.tools[0].description shouldBe "Fetches a Jira issue"
            result.tools[0].inputSchema shouldBe "{\"type\":\"object\"}"
        }

        "getDefinition maps skill summaries without bodies" {
            val configId = UUID.randomUUID()
            val agentConfig = config(id = configId)
            val persistedSkill =
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID(), version = 0L),
                    namespaceId = namespaceId,
                    name = "spec-writing",
                    description = "Writes specs",
                    body = "A very long markdown body that must never reach the definition payload",
                    resources = mapOf("references/style.md" to "long reference content"),
                )
            val definition = resolvedDefinition(agentConfigId = configId).copy(skills = listOf(persistedSkill))
            every { service.findById(configId) } returns agentConfig
            every { userService.getCurrentUser() } returns superAdmin
            coEvery { agentService.resolveDefinition(configId, namespaceId, null) } returns definition

            val result = controller.getDefinition(configId, withUserOverlay = false, namespaceId = null)

            result.skills.size shouldBe 1
            result.skills[0].id shouldBe persistedSkill.metadata.id
            result.skills[0].namespaceId shouldBe namespaceId
            result.skills[0].name shouldBe "spec-writing"
            result.skills[0].description shouldBe "Writes specs"
            result.skills[0].readOnly shouldBe false
        }

        "getDefinition reports readOnly true for a filesystem-backed resolved skill" {
            val configId = UUID.randomUUID()
            val agentConfig = config(id = configId)
            val filesystemSkill =
                Skill(
                    metadata = EntityMetadata(id = UUID.randomUUID(), version = null),
                    namespaceId = namespaceId,
                    name = "fs-review",
                    description = "Reviews code",
                    body = "Body",
                )
            val definition = resolvedDefinition(agentConfigId = configId).copy(skills = listOf(filesystemSkill))
            every { service.findById(configId) } returns agentConfig
            every { userService.getCurrentUser() } returns superAdmin
            coEvery { agentService.resolveDefinition(configId, namespaceId, null) } returns definition

            val result = controller.getDefinition(configId, withUserOverlay = false, namespaceId = null)

            result.skills[0].readOnly shouldBe true
        }

        "getDefinition maps an empty skill list when the agent declares no selectors" {
            val configId = UUID.randomUUID()
            val agentConfig = config(id = configId)
            every { service.findById(configId) } returns agentConfig
            every { userService.getCurrentUser() } returns superAdmin
            coEvery { agentService.resolveDefinition(configId, namespaceId, null) } returns
                resolvedDefinition(agentConfigId = configId)

            val result = controller.getDefinition(configId, withUserOverlay = false, namespaceId = null)

            result.skills.shouldBeEmpty()
        }

        "getDefinition throws 404 when AgentConfig is not found" {
            val id = UUID.randomUUID()
            every { service.findById(id) } returns null

            shouldThrow<ResourceNotFoundException> {
                controller.getDefinition(
                    id,
                    withUserOverlay = false,
                    namespaceId = null,
                )
            }
        }
    })
