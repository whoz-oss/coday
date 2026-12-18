package io.whozoss.agentos.agentConfig

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.prompt.PromptRepository
import io.whozoss.agentos.scheduledPrompt.ScheduledPromptRepository
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Delegates all persistence operations to [AgentConfigRepository].
 */
@Service
class AgentConfigServiceImpl(
    private val agentConfigRepository: AgentConfigRepository,
    private val promptRepository: PromptRepository,
    private val scheduledPromptRepository: ScheduledPromptRepository,
    private val userService: UserService,
) : AgentConfigService {
    override fun create(entity: AgentConfig): AgentConfig {
        requireValidName(entity.name)
        requireUniqueName(entity.namespaceId, entity.name, excludeId = null)
        return agentConfigRepository.save(entity)}

    override fun update(entity: AgentConfig): AgentConfig {
        // An unchanged name (legacy agents) is not re-validated: it is fixed on the next name edit (WZ-36434).
        val persistedName = agentConfigRepository.findById(entity.metadata.id)?.name
        if (persistedName != entity.name) {
            requireValidName(entity.name)
        }
        requireUniqueName(entity.namespaceId, entity.name, excludeId = entity.metadata.id)
        return agentConfigRepository.save(entity)}

    override fun findByIds(
        ids: Collection<UUID>,
        withRemoved: Boolean,
    ): List<AgentConfig> = agentConfigRepository.findByIds(ids, withRemoved)

    override fun findByParent(parentId: UUID?): List<AgentConfig> = agentConfigRepository.findByParent(parentId)

    @Transactional
    override fun delete(id: UUID): Boolean {
        val deleted = agentConfigRepository.delete(id)
        if (deleted) {
            val deletedPromptsCount = promptRepository.softDeleteByAgentConfigId(id)
            if (deletedPromptsCount > 0) {
                logger.info { "[AgentConfigService] Soft-deleted $deletedPromptsCount prompt(s) for deleted agentConfigId=$id" }
            }
            val deletedScheduledPromptsCount = scheduledPromptRepository.softDeleteWithPromptsByAgentConfigId(id)
            if (deletedScheduledPromptsCount > 0) {
                logger.info { "[AgentConfigService] Soft-deleted $deletedScheduledPromptsCount scheduled prompt(s) and their linked prompts for agentConfigId=$id" }
            }
        }
        return deleted
    }

    override fun deleteByParent(parentId: UUID?): Int = agentConfigRepository.deleteByParent(parentId)

    override fun findByName(
        namespaceId: UUID?,
        name: String,
    ): AgentConfig? =
        agentConfigRepository
            .findByParent(namespaceId)
            .firstOrNull { it.name.equals(name, ignoreCase = true) } ?: namespaceId?.let {
            agentConfigRepository.findByParent(null).firstOrNull { it.name.equals(name, ignoreCase = true) }
        }

    override fun findAvailableByUserExternalId(
        namespaceId: UUID,
        userExternalId: String,
    ): List<AgentConfig> {
        val user =
            userService.findByExternalId(userExternalId)
                ?: run {
                    logger.warn { "[AgentConfigService] User not found for the given externalId (namespace $namespaceId)" }
                    throw ResourceNotFoundException("User not found for externalId: $userExternalId")
                }
        return findDeployedByNamespaceIdAndUserIdAndName(
            namespaceId = namespaceId,
            userId = user.id,
            agentName = null,
        )
    }

    override fun findDeployedByNamespaceIdAndUserIdAndName(
        namespaceId: UUID?,
        userId: UUID?,
        agentName: String?,
    ): List<AgentConfig> =
        agentConfigRepository.findDeployedByNamespaceIdAndUserIdAndName(
            namespaceId = namespaceId,
            userId = userId,
            agentName = agentName,
        )

    override fun findByNamespace(
        namespaceId: UUID?,
        withDisabled: Boolean,
    ): List<AgentConfig> = agentConfigRepository.findByParent(namespaceId, withDisabled)

    override fun enable(id: UUID): AgentConfig {
        val existing =
            agentConfigRepository.findById(id)
                ?: throw ResourceNotFoundException("AgentConfig not found: $id")
        return agentConfigRepository.save(existing.copy(enabled = true))
    }

    @Transactional
    override fun disable(id: UUID): AgentConfig {
        val existing =
            agentConfigRepository.findById(id)
                ?: throw ResourceNotFoundException("AgentConfig not found: $id")
        val disabled = agentConfigRepository.save(existing.copy(enabled = false))
        val disabledCount = scheduledPromptRepository.disableByAgentConfigId(id)
        if (disabledCount > 0) {
            logger.info { "[AgentConfigService] Disabled $disabledCount scheduled prompt(s) for disabled agentConfigId=$id" }
        }
        return disabled
    }

    /**
     * Throws [BadRequestException] (HTTP 400) if [name] contains a character outside `A-Z a-z 0-9 - _`,
     * or is the reserved name `all` (any case), which is the `@all` mention.
     */
    private fun requireValidName(name: String) {
        if (!AgentConfigNameRule.isValid(name)) {
            throw BadRequestException(AgentConfigNameRule.MESSAGE)
        }
        if (AgentConfigNameRule.isReserved(name)) {
            throw BadRequestException(AgentConfigNameRule.RESERVED_MESSAGE)
        }
    }

    /**
     * Throws [IllegalArgumentException] if an active [AgentConfig] with the same [name]
     * (case-insensitive) already exists at the same scope ([namespaceId]).
     *
     * On update, pass [excludeId] = the entity being updated so it does not conflict
     * with itself.
     */
    private fun requireUniqueName(
        namespaceId: UUID?,
        name: String,
        excludeId: UUID?,
    ) {
        val conflict =
            agentConfigRepository
                .findByParent(namespaceId)
                .firstOrNull { it.name.equals(name, ignoreCase = true) && it.metadata.id != excludeId }
        if (conflict != null) {
            val scope = namespaceId?.toString() ?: "platform"
            throw IllegalArgumentException(
                "An AgentConfig named '$name' already exists at scope '$scope' (id=${conflict.metadata.id}).",
            )
        }
    }

    companion object : KLogging()
}
