package io.whozoss.agentos.agentConfig

import tools.jackson.databind.ObjectMapper
import org.springframework.beans.factory.annotation.Qualifier
import io.swagger.v3.oas.annotations.Operation
import io.whozoss.agentos.agent.AgentModelNotResolvedException
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.configFile.agentFileModel
import io.whozoss.agentos.entity.EntityCrudDelegate
import io.whozoss.agentos.entity.GetByIdsRequest
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.agentConfig.AgentConfigApi
import io.whozoss.agentos.sdk.api.agentConfig.AgentConfigDto
import io.whozoss.agentos.sdk.api.agentConfig.AgentConfigSearchRequest
import io.whozoss.agentos.sdk.api.agentConfig.AgentDefinitionDto
import io.whozoss.agentos.skill.toSummaryDto
import io.whozoss.agentos.sdk.api.agentConfig.LoopConfigGenerationRequest
import io.whozoss.agentos.sdk.api.agentConfig.LoopConfigGenerationResult
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.workflow.LoopConfigGenerationService
import io.whozoss.agentos.sdk.util.StringUtils.nullOrNotBlankItems
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import jakarta.validation.Valid
import mu.KLogging
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.UUID

/**
 * REST API for managing [AgentConfig] entities. Implements [AgentConfigApi] so external
 * consumers can declare a Feign client against the SDK interface.
 *
 * Authorization is declared via `@PreAuthorize` on each endpoint:
 * - READ: namespace MEMBER (transitive permission via `[:BELONGS_TO]`)
 * - update/delete/enable/disable/export: namespace MAINTAINER or ADMIN (`MAINTAIN`); deploying an agent stays
 *   a namespace ADMIN action ([io.whozoss.agentos.namespace.NamespaceController.deployAgents]): setting
 *   [AgentConfigDto.deployedOnNamespace] on create or update requires namespace ADMIN, while disabling or
 *   deleting a deployed agent is a maintainer action that undeploys it
 * - CREATE: namespace MAINTAINER or ADMIN (target namespace from payload)
 *
 * The `update` override preserves [AgentConfig.namespaceId] from the persisted entity
 * (mass-assignment guard); permission is checked declaratively before the body runs.
 *
 * **Platform agents** (namespaceId = null): the `@PreAuthorize` annotations on [create],
 * [update], and [delete] delegate to [PermissionServiceImpl.hasPermission] with a null
 * entityId. [PermissionServiceImpl] enforces the rule: READ is open to any authenticated
 * user; MAINTAIN/WRITE/DELETE with a null entityId return `false` for non-super-admins. Super-admins
 * bypass all checks via the `user.isAdmin` flag and are therefore the only callers who can
 * create, update, or delete platform-level agents.
 *
 * **Namespace deployment**: [AgentConfigDto.deployedOnNamespace] reads and writes the `DEPLOYED_TO` link between an
 * agent and its namespace, through [NamespaceService]. Every write of that link made here goes through
 * [applyNamespaceDeployment], which also writes the audit line. A disabled agent is never left deployed,
 * and enabling an agent never deploys it again.
 */
@RestController
@RequestMapping(
    "/api/agent-configs",
    produces = [MediaType.APPLICATION_JSON_VALUE],
)
class AgentConfigController(
    private val agentConfigService: AgentConfigService,
    private val agentService: AgentService,
    private val userService: UserService,
    private val permissionService: PermissionService,
    private val namespaceService: NamespaceService,
    @Qualifier("yamlExportMapper") private val yamlExportMapper: ObjectMapper,
    private val loopConfigGenerationService: LoopConfigGenerationService,
) : AgentConfigApi {
    private val crud =
        EntityCrudDelegate(
            service = agentConfigService,
            userService = userService,
            permissions = permissionService,
            entityType = EntityType.AGENT_CONFIG,
            toResource = { withDeployment(it as AgentConfig) },
            toDomain = { resource -> toDomain(resource) },
        )

    @GetMapping("/{id}")
    @PreAuthorize("hasPermission(#id, 'AgentConfig', 'READ')")
    @HideOnAccessDenied
    override fun getById(
        @PathVariable id: UUID,
    ): AgentConfigDto = crud.getById(id)

    @PostMapping("/by-ids", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("isAuthenticated()")
    override fun getByIds(
        @RequestBody request: io.whozoss.agentos.sdk.api.common.GetByIdsRequest,
    ): List<AgentConfigDto> = crud.getByIds(GetByIdsRequest(request.ids, request.withRemoved))

    @GetMapping("/by-parentId/{parentId}")
    @PreAuthorize("hasPermission(#parentId, 'Namespace', 'READ')")
    override fun listByParent(
        @PathVariable parentId: UUID,
        @RequestParam(required = false, defaultValue = "true") withDisabled: Boolean,
    ): List<AgentConfigDto> = withDeployment(agentConfigService.findByNamespace(parentId, withDisabled = withDisabled))

    @GetMapping("/platform")
    @PreAuthorize("isAuthenticated()")
    fun listPlatformAgents(
        @RequestParam(required = false, defaultValue = "false") withDisabled: Boolean,
    ): List<AgentConfigDto> = agentConfigService.findByNamespace(null, withDisabled = withDisabled).map(::toDto)

    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#resource.namespaceId, 'Namespace', 'MAINTAIN')")
    @ResponseStatus(HttpStatus.CREATED)
    override fun create(
        @Valid @RequestBody resource: AgentConfigDto,
    ): AgentConfigDto {
        // Refused before any write, so a 403 creates nothing.
        if (resource.deployedOnNamespace == true) resource.namespaceId?.let(::requireNamespaceAdmin)
        val created = crud.create(resource)
        val namespaceId = created.namespaceId
        val id = created.id
        return when {
            resource.deployedOnNamespace == true && created.enabled == true && namespaceId != null && id != null -> {
                applyNamespaceDeployment(namespaceId, id, from = false, to = true)
                created.copy(deployedOnNamespace = true)
            }
            else -> created
        }
    }

    @PutMapping("/{id}", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#id, 'AgentConfig', 'MAINTAIN')")
    override fun update(
        @PathVariable id: UUID,
        @Valid @RequestBody resource: AgentConfigDto,
    ): AgentConfigDto {
        val existing =
            agentConfigService.findById(id)
                ?: throw ResourceNotFoundException("AgentConfig not found: $id")
        SubAgentSelectorValidation.requireNoNewIdSelectors(resource.subAgents, existing.subAgents)
        val executionMode = resource.requestedExecutionMode()
        val enabled = resource.enabled ?: existing.enabled
        val namespaceId = existing.namespaceId
        val current = isDeployedOnNamespace(existing)
        val target =
            when {
                namespaceId == null -> null // platform agent: the field is ignored
                !enabled -> false // a disabled agent is never left deployed
                else -> resource.deployedOnNamespace ?: current // null keeps the current state
            }
        val deploymentChanges = namespaceId != null && target != null && target != current
        // Only an explicit change asks for admin: the undeploy forced by a disabled agent is a maintainer action.
        // Refused before any write, so a 403 leaves the agent untouched.
        if (deploymentChanges && enabled) requireNamespaceAdmin(namespaceId)
        @Suppress("DEPRECATION")
        val saved =
            agentConfigService.update(
                existing.copy(
                    name = resource.name,
                    description = resource.description,
                    instructions = resource.instructions,
                    modelName = resource.modelName,
                    integrations = resource.integrations,
                    executionMode = executionMode,
                    advancedExecution = executionMode == ExecutionMode.ADVANCED,
                    externalMetadata = resource.externalMetadata,
                    enabled = enabled,
                    subAgents = resource.subAgents.nullOrNotBlankItems(),
                    delegationModels = resource.delegationModels.nullOrNotBlankItems(),
                    delegationTimeoutSeconds = resource.delegationTimeoutSeconds,
                    skillSelectors = resource.skillSelectors.nullOrNotBlankItems(),
                    loopConfig = resource.loopConfig,
                ),
            )
        if (deploymentChanges) applyNamespaceDeployment(namespaceId, id, from = current == true, to = target == true)
        return withDeployment(saved)
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasPermission(#id, 'AgentConfig', 'MAINTAIN')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    override fun delete(
        @PathVariable id: UUID,
    ) = crud.delete(id)

    @PostMapping("/{id}/enable")
    @PreAuthorize("hasPermission(#id, 'AgentConfig', 'MAINTAIN')")
    override fun enable(
        @PathVariable id: UUID,
    ): AgentConfigDto {
        logger.debug { "[AgentConfig] Enabling agent config $id" }
        return withDeployment(agentConfigService.enable(id))
    }

    @PostMapping("/{id}/disable")
    @PreAuthorize("hasPermission(#id, 'AgentConfig', 'MAINTAIN')")
    override fun disable(
        @PathVariable id: UUID,
    ): AgentConfigDto {
        logger.debug { "[AgentConfig] Disabling agent config $id" }
        val existing =
            agentConfigService.findById(id)
                ?: throw ResourceNotFoundException("AgentConfig not found: $id")
        // A disabled agent is never left deployed. A filesystem agent has no edge to remove.
        val namespaceId = existing.namespaceId?.takeUnless { existing.isFilesystemOnly }
        val wasDeployed = namespaceId != null && id in namespaceService.findDeployedAgentIds(namespaceId)
        val disabled = agentConfigService.disable(id)
        if (wasDeployed) applyNamespaceDeployment(namespaceId, id, from = true, to = false)
        return withDeployment(disabled)
    }

    @PostMapping("/search", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#request.namespaceId, 'Namespace', 'READ')")
    override fun search(
        @Valid @RequestBody request: AgentConfigSearchRequest,
    ): List<AgentConfigDto> =
        withDeployment(agentConfigService.findAvailableByUserExternalId(request.namespaceId, request.userExternalId))

    @Operation(
        summary = "Export an AgentConfig as a YAML file",
        description = "Returns the agent config as a downloadable YAML file, ready to be placed in " +
            "the namespace `agents/` directory under `configPath`. " +
            "Only the fields meaningful in a filesystem config are included. " +
            "Scope metadata (`id`, `namespaceId`, `enabled`, `advancedExecution`, `externalMetadata`) is intentionally omitted.",
    )
    @GetMapping("/{id}/export", produces = [MediaType.APPLICATION_YAML_VALUE])
    @PreAuthorize("hasPermission(#id, 'AgentConfig', 'MAINTAIN')")
    @HideOnAccessDenied
    fun export(
        @PathVariable id: UUID,
    ): ResponseEntity<String> {
        val entity =
            agentConfigService.findById(id)
                ?: throw ResourceNotFoundException("AgentConfig not found: $id")
        val yaml = yamlExportMapper.writeValueAsString(agentFileModel(entity))
        val filename = entity.name.lowercase().replace(Regex("[^a-z0-9]+"), "-") + ".yaml"
        return ResponseEntity
            .ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"$filename\"")
            .contentType(MediaType.parseMediaType(MediaType.APPLICATION_YAML_VALUE))
            .body(yaml)
    }

    @GetMapping("/{id}/definition")
    @PreAuthorize("hasPermission(#id, 'AgentConfig', 'READ')")
    @HideOnAccessDenied
    override suspend fun getDefinition(
        @PathVariable id: UUID,
        @RequestParam(required = false, defaultValue = "false") withUserOverlay: Boolean,
        @RequestParam(required = false) namespaceId: UUID?,
    ): AgentDefinitionDto {
        val agentConfig =
            agentConfigService.findById(id)
                ?: throw ResourceNotFoundException("AgentConfig not found: $id")
        val resolvedNamespaceId =
            agentConfig.namespaceId ?: namespaceId
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "namespaceId query parameter is required for platform-level agent configs",
                )
        val resolvedUserId = if (withUserOverlay) userService.getCurrentUser().metadata.id else null
        val definition =
            try {
                agentService.resolveDefinition(
                    agentConfigId = id,
                    namespaceId = resolvedNamespaceId,
                    userId = resolvedUserId,
                )
            } catch (e: AgentModelNotResolvedException) {
                throw UnprocessableEntityException(e.message.orEmpty())
            }
        return AgentDefinitionDto(
            agentConfigId = definition.agentConfigId,
            name = definition.name,
            systemPrompt = definition.systemPrompt,
            instructions = definition.instructions,
            resolvedModelApiName = definition.resolvedModelApiName,
            resolvedProviderName = definition.resolvedProviderName,
            tools =
                definition.tools.map { tool ->
                    AgentDefinitionDto.ToolSummary(
                        name = tool.name,
                        description = tool.description,
                        inputSchema = tool.inputSchema,
                    )
                },
            skills = definition.skills.map(::toSummaryDto),
            executionMode = definition.executionMode,
            advancedExecution = definition.executionMode == ExecutionMode.ADVANCED,
            namespaceId = definition.namespaceId,
            userId = definition.userId,
        )
    }

    /**
     * POST /api/agent-configs/{id}/loop-config/generate
     *
     * Translates a natural-language [LoopConfigGenerationRequest.description] into the
     * search block `{ "search": { "tool", "params" } }` of a loop configuration. It is a proposal,
     * not a complete loop configuration: the `act` block is missing and is left to the caller.
     * The LLM is resolved from the agent's own model configuration.
     *
     * Authorization: MAINTAIN on the AgentConfig, declarative. For a namespace-scoped agent it is held by the namespace
     * MAINTAINERs and ADMINs, the bar of `POST /api/scheduled-prompts/generate`: the call is billed to the namespace's
     * model, and its output is only useful to someone who can configure a loop there. For a platform agent it is
     * super-admin only.
     *
     * The [LoopConfigGenerationRequest.searchToolName] must match a tool available to
     * this agent. When it does not, the response has `loopConfig = null` and a descriptive
     * message in `warning`.
     *
     * @param id  AgentConfig UUID.
     * @param namespaceId  Required for platform-level agent configs (namespaceId = null);
     *   ignored for namespace-scoped ones.
     */
    @Operation(
        summary = "Generate the loop-config search block from a natural-language description",
        description = "Uses the agent's configured LLM to translate a plain-English description " +
            "into the `search` block (`tool` and `params`) of a loop configuration. The `act` block is not " +
            "generated: the result is a proposal to complete, not a complete loop configuration.",
    )
    @PostMapping(
        "/{id}/loop-config/generate",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#id, 'AgentConfig', 'MAINTAIN')")
    @HideOnAccessDenied
    suspend fun generateLoopConfig(
        @PathVariable id: UUID,
        @RequestParam(required = false) namespaceId: UUID?,
        @Valid @RequestBody request: LoopConfigGenerationRequest,
    ): LoopConfigGenerationResult {
        val agentConfig =
            agentConfigService.findById(id)
                ?: throw ResourceNotFoundException("AgentConfig not found: $id")
        val resolvedNamespaceId =
            agentConfig.namespaceId ?: namespaceId
                ?: throw ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "namespaceId query parameter is required for platform-level agent configs",
                )
        val resolvedUserId = userService.getCurrentUser().metadata.id
        logger.info {
            "[AgentConfig] Generating loop config for agent $id in namespace $resolvedNamespaceId " +
                "(user=$resolvedUserId, tool=${request.searchToolName ?: "<auto>"})"
        }
        val definition =
            agentService.resolveDefinition(
                agentConfigId = id,
                namespaceId = resolvedNamespaceId,
                userId = resolvedUserId,
            )
        return loopConfigGenerationService.generate(
            definition = definition,
            searchToolName = request.searchToolName,
            description = request.description,
        )
    }

    companion object : KLogging()

    /** Whether [config] is deployed directly on its namespace: null for a platform agent. */
    private fun isDeployedOnNamespace(config: AgentConfig): Boolean? =
        config.namespaceId?.let { namespaceId ->
            // A filesystem agent is implicitly deployed: resolution adds every one of them for the namespace.
            config.isFilesystemOnly || config.id in namespaceService.findDeployedAgentIds(namespaceId)
        }

    /** The DTOs with [AgentConfigDto.deployedOnNamespace] filled: one edge lookup per namespace, null for platform agents. */
    private fun withDeployment(configs: List<AgentConfig>): List<AgentConfigDto> {
        val deployedByNamespace =
            configs
                .filterNot { it.isFilesystemOnly }
                .mapNotNull { it.namespaceId }
                .distinct()
                .associateWith { namespaceService.findDeployedAgentIds(it) }
        return configs.map { config ->
            toDto(config).copy(
                deployedOnNamespace =
                    config.namespaceId?.let { config.isFilesystemOnly || config.id in deployedByNamespace.getValue(it) },
            )
        }
    }

    private fun withDeployment(config: AgentConfig): AgentConfigDto = withDeployment(listOf(config)).single()

    /** Namespace WRITE (namespace ADMIN, or super-admin) is needed to change the namespace deployment of an agent. */
    private fun requireNamespaceAdmin(namespaceId: UUID) {
        val user = userService.getCurrentUser()
        if (!permissionService.hasPermission(user.id.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.WRITE)) {
            throw AccessDeniedException("Only a namespace admin can change the namespace deployment of an agent")
        }
    }

    /**
     * The only place of this controller that writes the `DEPLOYED_TO` link between an agent and its namespace.
     * Writes the audit line of the change: ids only, no names or e-mails.
     */
    private fun applyNamespaceDeployment(
        namespaceId: UUID,
        agentId: UUID,
        from: Boolean,
        to: Boolean,
    ) {
        when {
            to -> namespaceService.deployAgents(namespaceId, listOf(agentId))
            else -> namespaceService.undeployAgents(namespaceId, listOf(agentId))
        }
        logger.info {
            "[AgentConfig] user ${userService.getCurrentUser().id} changed namespace deployment of agent $agentId " +
                "in namespace $namespaceId: $from->$to at ${Instant.now()}"
        }
    }
}

/**
 * Execution mode requested by a client: [AgentConfigDto.executionMode] when present, otherwise the
 * deprecated [AgentConfigDto.advancedExecution] flag (`true` → ADVANCED, absent/`false` → SIMPLE).
 *
 * Both persisted fields are derived from this single value so the deprecated flag stays consistent
 * for legacy readers, whichever field the client sent.
 */
@Suppress("DEPRECATION")
private fun AgentConfigDto.requestedExecutionMode(): ExecutionMode =
    executionMode ?: if (advancedExecution == true) ExecutionMode.ADVANCED else ExecutionMode.SIMPLE

@Suppress("DEPRECATION")
internal fun toDomain(resource: AgentConfigDto): AgentConfig {
    SubAgentSelectorValidation.requireNameSelectors(resource.subAgents)
    val metadata = EntityMetadata(id = resource.id ?: UUID.randomUUID())
    val executionMode = resource.requestedExecutionMode()
    return AgentConfig(
        metadata = metadata,
        namespaceId = resource.namespaceId,
        name = resource.name,
        description = resource.description,
        instructions = resource.instructions,
        modelName = resource.modelName,
        integrations = resource.integrations,
        executionMode = executionMode,
        advancedExecution = executionMode == ExecutionMode.ADVANCED,
        externalMetadata = resource.externalMetadata,
        enabled = resource.enabled ?: false,
        subAgents = resource.subAgents.nullOrNotBlankItems(),
        delegationModels = resource.delegationModels.nullOrNotBlankItems(),
        delegationTimeoutSeconds = resource.delegationTimeoutSeconds,
        skillSelectors = resource.skillSelectors.nullOrNotBlankItems(),
        loopConfig = resource.loopConfig,
    )
}

@Suppress("DEPRECATION")
internal fun toDto(entity: AgentConfig) =
    AgentConfigDto(
        id = entity.metadata.id,
        namespaceId = entity.namespaceId,
        name = entity.name,
        description = entity.description,
        instructions = entity.instructions,
        modelName = entity.modelName,
        integrations = entity.integrations,
        // Both derived from the resolved mode: legacy configs (executionMode = null) expose their mode,
        // and the deprecated flag never contradicts executionMode.
        executionMode = entity.resolvedExecutionMode,
        advancedExecution = (entity.resolvedExecutionMode == ExecutionMode.ADVANCED).takeIf { it },
        externalMetadata = entity.externalMetadata,
        createdBy = entity.metadata.createdBy,
        createdOn = entity.metadata.created,
        updatedBy = entity.metadata.modifiedBy,
        updatedOn = entity.metadata.modified,
        enabled = entity.enabled,
        subAgents = entity.subAgents,
        delegationModels = entity.delegationModels,
        delegationTimeoutSeconds = entity.delegationTimeoutSeconds,
        skillSelectors = entity.skillSelectors,
        loopConfig = entity.loopConfig,
    )
