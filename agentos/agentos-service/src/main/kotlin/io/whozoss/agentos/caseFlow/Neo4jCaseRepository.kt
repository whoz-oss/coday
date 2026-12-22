package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.persistence.Neo4jChildLinkService
import mu.KLogging
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Neo4j-backed implementation of [CaseRepository].
 *
 * Delegates to [CaseNodeNeo4jRepository] for all storage operations,
 * converting between [Case] domain objects and [CaseNode] graph projections.
 *
 * Parent type is [UUID] representing the namespaceId.
 */
open class Neo4jCaseRepository(
    private val caseNodeNeo4jRepository: CaseNodeNeo4jRepository,
    private val childLinkService: Neo4jChildLinkService,
    private val clock: Clock,
) : CaseRepository {
    override fun save(entity: Case): Case =
        caseNodeNeo4jRepository
            .save(CaseNode.fromDomain(entity.copy(metadata = entity.metadata.copy(modified = Instant.now(clock)))))
            .also { childLinkService.link("Case", it.id, "Namespace", entity.namespaceId.toString()) }
            .also { savedCase ->
                savedCase.createdBy?.let { createdBy ->
                    childLinkService.link("Case", savedCase.id, "User", createdBy, relationship = "CREATED_BY")
                }
            }.toDomain()
            .also { logger.debug { "[Neo4jCaseRepository] Saved case ${it.id} under namespace ${entity.namespaceId}" } }

    override fun findByIds(
        ids: Collection<UUID>,
        withRemoved: Boolean,
    ): List<Case> =
        caseNodeNeo4jRepository
            .findAllById(ids.map { it.toString() })
            .filter { withRemoved || it.removed != true }
            .map { it.toDomain() }

    override fun findByParent(parentId: UUID): List<Case> =
        caseNodeNeo4jRepository
            .findActiveByNamespaceId(parentId.toString())
            .map { it.toDomain() }

    override fun findAccessibleByUserInNamespace(
        userId: UUID,
        namespaceId: UUID,
    ): List<Case> =
        caseNodeNeo4jRepository
            .findAccessibleByUserInNamespace(
                userId = userId.toString(),
                namespaceId = namespaceId.toString(),
            ).map { it.toDomain() }

    override fun findConcerningUser(userId: UUID): List<Case> =
        caseNodeNeo4jRepository
            .findConcerningUser(userId = userId.toString())
            .map { it.toDomain() }

    override fun findConcerningUserInNamespace(
        userId: UUID,
        namespaceId: UUID,
    ): List<Case> =
        caseNodeNeo4jRepository
            .findConcerningUserInNamespace(
                userId = userId.toString(),
                namespaceId = namespaceId.toString(),
            ).map { it.toDomain() }

    override fun findByProject(projectId: UUID): List<Case> =
        caseNodeNeo4jRepository
            .findActiveByProjectId(projectId.toString())
            .map { it.toDomain() }

    override fun lastModifiedByProject(projectIds: Collection<UUID>): Map<UUID, Instant> =
        if (projectIds.isEmpty()) {
            emptyMap()
        } else {
            caseNodeNeo4jRepository
                .findLastModifiedByProjectIds(projectIds.map { it.toString() })
                .associate { row ->
                    // Raw Map projection: the driver gives a ZonedDateTime, no entity converter runs.
                    UUID.fromString(row["projectId"] as String) to (row["lastModified"] as java.time.ZonedDateTime).toInstant()
                }
        }

    override fun findByEnvironmentId(
        environmentId: UUID,
        withRemoved: Boolean,
    ): List<Case> =
        caseNodeNeo4jRepository
            .findByEnvironmentId(environmentId.toString())
            .filter { withRemoved || it.removed != true }
            .map { it.toDomain() }

    override fun findUnstampedDescendants(caseId: UUID): List<Case> {
        val seen = mutableSetOf(caseId.toString())
        val found = mutableListOf<CaseNode>()
        var frontier = listOf(caseId.toString())
        repeat(MAX_DESCENDANT_DEPTH) {
            if (frontier.isEmpty()) return@repeat
            val children = caseNodeNeo4jRepository.findByParentCaseIds(frontier).filter { seen.add(it.id) }
            found += children
            frontier = children.map { it.id }
        }
        return found.filter { it.removed != true && it.environmentId == null }.map { it.toDomain() }
    }

    override fun delete(id: UUID): Boolean =
        findByIds(listOf(id))
            .firstOrNull()
            ?.let { case -> saveChange(case) { it.copy(metadata = it.metadata.markAsRemoved()) } }
            ?.also { logger.debug { "[Neo4jCaseRepository] Soft-deleted case $id" } } != null

    override fun findActiveByParentCaseId(parentCaseId: UUID): List<Case> =
        caseNodeNeo4jRepository
            .findActiveByParentCaseId(parentCaseId.toString())
            .map { it.toDomain() }

    override fun findActiveDescendants(caseId: UUID): List<Case> =
        caseNodeNeo4jRepository
            .findActiveDescendants(caseId.toString())
            .map { it.toDomain() }

    override fun findDescendants(caseId: UUID): List<Case> =
        caseNodeNeo4jRepository
            .findDescendants(caseId.toString())
            .map { it.toDomain() }
            .distinctBy { it.id }

    override fun countAncestorDepth(caseId: UUID): Int = caseNodeNeo4jRepository.countAncestorDepth(caseId.toString())

    override fun linkParentToChild(
        parentCaseId: UUID,
        childCaseId: UUID,
    ) = caseNodeNeo4jRepository.linkParentToChild(parentCaseId.toString(), childCaseId.toString())

    @Transactional
    override fun deleteByParent(parentId: UUID): Int {
        val active = caseNodeNeo4jRepository.findActiveByNamespaceId(parentId.toString())
        caseNodeNeo4jRepository.saveAll(active.map { it.copy(removed = true) })
        logger.debug { "[Neo4jCaseRepository] Soft-deleted ${active.size} cases under namespace $parentId" }
        return active.size
    }

    companion object : KLogging() {
        /** Far above the delegation limit: it only ends a cycle in damaged data. */
        private const val MAX_DESCENDANT_DEPTH = 64
    }
}
