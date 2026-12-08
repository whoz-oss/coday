package io.whozoss.agentos.skill

import io.whozoss.agentos.persistence.Neo4jChildLinkService
import mu.KLogging
import org.springframework.data.repository.findByIdOrNull
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Neo4j-backed implementation of [SkillRepository].
 *
 * [save] is `@Transactional` so the entity write and the BELONGS_TO link are part of a single
 * Neo4j transaction. Platform-level skills (`namespaceId == null`) skip the link step.
 *
 * [findByParent] delegates to [findByNamespaceId] by convention.
 */
open class Neo4jSkillRepository(
    private val neo4jRepository: SkillNodeNeo4jRepository,
    private val childLinkService: Neo4jChildLinkService,
) : SkillRepository {
    @Transactional
    open override fun save(entity: Skill): Skill =
        neo4jRepository
            .save(SkillNode.fromDomain(entity).overRemovedNode())
            .also { savedNode ->
                entity.namespaceId?.let { nsId ->
                    childLinkService.link("Skill", savedNode.id, "Namespace", nsId.toString())
                }
            }.toDomain()
            .also {
                logger.debug {
                    "[Neo4jSkillRepository] Saved skill ${it.id} ('${entity.name}') " +
                        "scope=(namespaceId=${entity.namespaceId})"
                }
            }

    @Transactional(readOnly = true)
    open override fun findByIds(
        ids: Collection<UUID>,
        withRemoved: Boolean,
    ): List<Skill> =
        neo4jRepository
            .findAllById(ids.map { it.toString() })
            .filter { withRemoved || it.removed != true }
            .map { it.toDomain() }

    @Transactional(readOnly = true)
    open override fun findByParent(parentId: UUID): List<Skill> = findByNamespaceId(parentId)

    @Transactional(readOnly = true)
    open override fun findByNamespaceId(namespaceId: UUID): List<Skill> =
        neo4jRepository
            .findActiveByNamespaceId(namespaceId.toString())
            .map { it.toDomain() }

    @Transactional(readOnly = true)
    open override fun findPlatform(): List<Skill> =
        neo4jRepository
            .findActivePlatform()
            .map { it.toDomain() }

    @Transactional(readOnly = true)
    open override fun findByNameInNamespace(
        namespaceId: UUID?,
        name: String,
    ): Skill? =
        neo4jRepository
            .findActiveByDoubleKey(SkillNode.computeDoubleKey(namespaceId, name))
            ?.toDomain()

    @Transactional(readOnly = true)
    open override fun findByNamespaceIdAndNames(
        namespaceId: UUID,
        names: Collection<String>,
    ): List<Skill> {
        if (names.isEmpty()) return emptyList()
        val lowercased = names.map { it.lowercase() }
        return neo4jRepository
            .findByNamespaceIdAndNames(namespaceId.toString(), lowercased)
            .map { it.toDomain() }
    }

    override fun delete(id: UUID): Boolean =
        neo4jRepository
            .findByIdOrNull(id.toString())
            ?.takeIf { it.removed != true }
            ?.let { node ->
                neo4jRepository.save(
                    node.copy(
                        removed = true,
                        doubleKey = SkillNode.tombstoneDoubleKey(node.id),
                    ),
                )
                logger.debug { "[Neo4jSkillRepository] Soft-deleted skill $id" }
                true
            } ?: false

    @Transactional
    open override fun deleteByParent(parentId: UUID): Int {
        val active = neo4jRepository.findActiveByNamespaceId(parentId.toString())
        neo4jRepository.saveAll(
            active.map {
                it.copy(
                    removed = true,
                    doubleKey = SkillNode.tombstoneDoubleKey(it.id),
                )
            },
        )
        logger.debug { "[Neo4jSkillRepository] Soft-deleted ${active.size} skills under namespace $parentId" }
        return active.size
    }

    /**
     * Saves a skill file again over the removed node of its deleted database copy, which holds its id:
     * see `Neo4jAgentConfigRepository.overRemovedNode`, which also says why it must be of the same namespace.
     */
    private fun SkillNode.overRemovedNode(): SkillNode =
        if (version != null) {
            this
        } else {
            neo4jRepository
                .findByIdOrNull(id)
                ?.takeIf { it.removed == true && it.namespaceId == namespaceId }
                ?.let { copy(version = it.version) }
                ?: this
        }

    companion object : KLogging()
}
