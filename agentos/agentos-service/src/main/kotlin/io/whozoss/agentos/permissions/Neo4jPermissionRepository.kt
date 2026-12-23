package io.whozoss.agentos.permissions

import io.whozoss.agentos.logging.errorSafe
import mu.KLogging

/**
 * Neo4j implementation of PermissionRepository using the Spring Data Neo4j pattern.
 * This acts as a bridge to the PermissionNodeNeo4jRepository, handling
 * error handling according to the fail-closed security model.
 *
 * IMPORTANT: This implementation follows the correct Spring Data Neo4j pattern,
 * NOT using Driver.session() directly. All Neo4j operations go through the
 * PermissionNodeNeo4jRepository with its @Query annotations.
 */
class Neo4jPermissionRepository(
    private val permissionNodeRepository: PermissionNodeNeo4jRepository,
) : PermissionRepository {
    companion object : KLogging() {
        /**
         * Entity types where a namespace MEMBER does NOT gain transitive READ
         * through the parent namespace — only via a direct relation on the
         * entity itself, or through namespace ADMIN transitivity.
         *
         * Rationale (, FR15): these entities are "owner-private" — each
         * one has a creator who is auto-granted ADMIN on creation.
         * Letting every namespace MEMBER see every owner-private entity would
         * break content isolation.
         */
        private val OWNER_PRIVATE_ENTITY_TYPES: Set<EntityType> = setOf(EntityType.CASE, EntityType.PROJECT)

        /**
         * Entity types that can exist in "platform scope" (namespaceId = null) and
         * for which platform-scoped instances are readable by any authenticated user.
         *
         * When [hasTransitivePermission] is called with READ on one of these types and
         * the entity has no BELONGS_TO edge to any Namespace, the check returns true
         * so that every authenticated caller can read platform-level content without
         * requiring an explicit permission grant.
         *
         * Platform-scoped instances of these types carry no BELONGS_TO edge; the
         * absence of that edge is the signal used by the Cypher query
         * [PermissionNodeNeo4jRepository.isPlatformScoped].
         *
         * Covers: [EntityType.PROMPT], [EntityType.AGENT_CONFIG],
         * [EntityType.INTEGRATION_CONFIG], [EntityType.AI_PROVIDER], [EntityType.AI_MODEL],
         * [EntityType.SKILL], [EntityType.AUTH_SETTING].
         */
        private val PLATFORM_SCOPABLE_ENTITY_TYPES: Set<EntityType> = setOf(
                EntityType.PROMPT,
                EntityType.AGENT_CONFIG,
                EntityType.INTEGRATION_CONFIG,
                EntityType.AI_PROVIDER,
                EntityType.AI_MODEL,
                EntityType.SKILL,
                EntityType.AUTH_SETTING,
            )
    }

    override fun hasDirectPermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    ): Boolean =
        try {
            when (entityType) {
                // A case follows the project-aware rule: a direct edge counts only while the user still holds a
                // relation on the project of the case. A namespace-level case is unchanged.
                EntityType.CASE ->
                    when (relation) {
                        // MAINTAINER is never a case relation; on owner-private cases the MAINTAIN threshold is the
                        // ADMIN one, so a direct case ADMIN edge is the equivalent.
                        PermissionRelation.ADMIN, PermissionRelation.MAINTAINER ->
                            permissionNodeRepository.hasDirectCaseAdminInSilo(userId = userId, caseId = entityId)
                        PermissionRelation.MEMBER ->
                            permissionNodeRepository.hasDirectCaseMemberInSilo(userId = userId, caseId = entityId)
                    }
                else -> hasDirectPermissionOnEntity(userId, entityType, entityId, relation)
            }
        } catch (e: Exception) {
            logger.errorSafe(e) { "Error checking direct permission for user=$userId, entity=$entityType:$entityId, relation=$relation" }
            false // Fail-closed: any error returns false
        }

    private fun hasDirectPermissionOnEntity(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    ): Boolean =
        when (relation) {
            PermissionRelation.ADMIN -> {
                permissionNodeRepository.hasAdminPermission(
                    userId = userId,
                    entityId = entityId,
                    entityLabel = entityType.label,
                )
            }

            PermissionRelation.MAINTAINER -> {
                permissionNodeRepository.hasMaintainerOrAdminPermission(
                    userId = userId,
                    entityId = entityId,
                    entityLabel = entityType.label,
                )
            }

            PermissionRelation.MEMBER -> {
                permissionNodeRepository.hasMemberOrAdminPermission(
                    userId = userId,
                    entityId = entityId,
                    entityLabel = entityType.label,
                )
            }
        }

    override fun hasTransitivePermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    ): Boolean {
        return try {
            // Only check transitive permissions for namespace child entities
            if (!isNamespaceChildEntity(entityType)) {
                return false
            }

            when (relation) {
                PermissionRelation.ADMIN -> {
                    permissionNodeRepository.hasAdminAccessViaNamespace(
                        userId = userId,
                        entityId = entityId,
                        entityLabel = entityType.label,
                    ) ||
                        (
                            entityType == EntityType.CASE &&
                                permissionNodeRepository.hasCaseAccessViaProjectAdmin(userId = userId, caseId = entityId)
                        )
                }

                PermissionRelation.MAINTAINER -> {
                    // A namespace MAINTAINER never reaches owner-private children (Case): only a
                    // namespace ADMIN does, so the MAINTAIN threshold on them is the ADMIN one.
                    if (entityType in OWNER_PRIVATE_ENTITY_TYPES) {
                        permissionNodeRepository.hasAdminAccessViaNamespace(
                            userId = userId,
                            entityId = entityId,
                            entityLabel = entityType.label,
                        )
                    } else {
                        permissionNodeRepository.hasMaintainerAccessViaNamespace(
                            userId = userId,
                            entityId = entityId,
                            entityLabel = entityType.label,
                        )
                    }
                }

                PermissionRelation.MEMBER -> {
                    if (entityType in OWNER_PRIVATE_ENTITY_TYPES) {
                        // Owner-private entities (e.g. Case, FR15): a namespace MEMBER
                        // or MAINTAINER does NOT get transitive READ on children — only a namespace
                        // ADMIN does, or the user with a direct relation on the entity
                        // (handled in hasDirectPermission upstream). A project case is also
                        // readable by the members of its project.
                        permissionNodeRepository.hasAdminAccessViaNamespace(
                            userId = userId,
                            entityId = entityId,
                            entityLabel = entityType.label,
                        ) ||
                            (
                                entityType == EntityType.CASE &&
                                    permissionNodeRepository.hasCaseAccessViaProjectMember(userId = userId, caseId = entityId)
                            )
                    } else {
                        // Shared entities (AgentConfig, IntegrationConfig, AiProvider,
                        // AiModel, Prompt, Skill, AuthSetting): namespace MEMBERs legitimately inherit READ
                        // through the namespace (FR21, FR27, FR32, FR35), except on another user's personal
                        // overlay (userId set): through a non-ADMIN edge only shared rows (userId null) and
                        // the caller's own rows are reached. Namespace ADMINs reach every row.
                        //
                        // For platform-scopable types (e.g. Prompt, Skill), also grant READ
                        // when the entity has no BELONGS_TO edge — i.e. it is
                        // platform-scoped and readable by any authenticated user.
                        val hasNamespaceAccess = permissionNodeRepository.hasReadAccessViaNamespace(
                            userId = userId,
                            entityId = entityId,
                            entityLabel = entityType.label,
                        )
                        hasNamespaceAccess ||
                            (entityType in PLATFORM_SCOPABLE_ENTITY_TYPES &&
                                permissionNodeRepository.isPlatformScoped(
                                    entityId = entityId,
                                    entityLabel = entityType.label,
                                ))
                    }
                }
            }
        } catch (e: Exception) {
            logger.errorSafe(e) { "Error checking transitive permission for user=$userId, entity=$entityType:$entityId, relation=$relation" }
            false // Fail-closed: any error returns false
        }
    }

    override fun grantPermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    ) {
        try {
            when (relation) {
                PermissionRelation.ADMIN -> {
                    permissionNodeRepository.createAdminPermission(
                        userId = userId,
                        entityId = entityId,
                        entityLabel = entityType.label,
                    )
                }

                PermissionRelation.MAINTAINER -> {
                    permissionNodeRepository.createMaintainerPermission(
                        userId = userId,
                        entityId = entityId,
                        entityLabel = entityType.label,
                    )
                }

                PermissionRelation.MEMBER -> {
                    permissionNodeRepository.createMemberPermission(
                        userId = userId,
                        entityId = entityId,
                        entityLabel = entityType.label,
                    )
                }
            }
            logger.info { "Granted $relation permission to user=$userId on $entityType:$entityId" }
        } catch (e: Exception) {
            logger.errorSafe(e) { "Error granting permission for user=$userId, entity=$entityType:$entityId, relation=$relation" }
            throw e
        }
    }

    override fun revokePermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    ) {
        try {
            when (relation) {
                PermissionRelation.ADMIN -> {
                    permissionNodeRepository.deleteAdminPermission(
                        userId = userId,
                        entityId = entityId,
                        entityLabel = entityType.label,
                    )
                }

                PermissionRelation.MAINTAINER -> {
                    permissionNodeRepository.deleteMaintainerPermission(
                        userId = userId,
                        entityId = entityId,
                        entityLabel = entityType.label,
                    )
                }

                PermissionRelation.MEMBER -> {
                    permissionNodeRepository.deleteMemberPermission(
                        userId = userId,
                        entityId = entityId,
                        entityLabel = entityType.label,
                    )
                }
            }
            logger.info { "Revoked $relation permission from user=$userId on $entityType:$entityId" }
        } catch (e: Exception) {
            logger.errorSafe(e) { "Error revoking permission for user=$userId, entity=$entityType:$entityId, relation=$relation" }
            throw e
        }
    }

    override fun listUsersWithPermission(
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation?,
    ): List<String> =
        try {
            when (relation) {
                PermissionRelation.ADMIN -> {
                    permissionNodeRepository.findUsersWithAdminPermission(
                        entityId = entityId,
                        entityLabel = entityType.label,
                    )
                }

                PermissionRelation.MAINTAINER -> {
                    permissionNodeRepository.findUsersWithMaintainerPermission(
                        entityId = entityId,
                        entityLabel = entityType.label,
                    )
                }

                PermissionRelation.MEMBER -> {
                    permissionNodeRepository.findUsersWithMemberPermission(
                        entityId = entityId,
                        entityLabel = entityType.label,
                    )
                }

                null -> {
                    permissionNodeRepository.findUsersWithAnyPermission(
                        entityId = entityId,
                        entityLabel = entityType.label,
                    )
                }
            }
        } catch (e: Exception) {
            logger.errorSafe(e) { "Error listing users with permission on $entityType:$entityId, relation=$relation" }
            emptyList() // Fail-closed: return empty list on error
        }

    // TODO: used only for namespace, to un-generalize ?
    override fun listEntitiesForUser(
        userId: String,
        entityType: EntityType,
        relation: PermissionRelation,
    ): List<String> =
        try {
            // Include both direct and transitive permissions
            when (relation) {
                PermissionRelation.ADMIN -> {
                    if (isNamespaceChildEntity(entityType)) {
                        permissionNodeRepository.findEntitiesWhereUserIsAdminTransitive(
                            userId = userId,
                            entityLabel = entityType.label,
                        )
                    } else {
                        permissionNodeRepository.findEntitiesWhereUserIsAdmin(
                            userId = userId,
                            entityLabel = entityType.label,
                        )
                    }
                }

                PermissionRelation.MAINTAINER -> {
                    when {
                        // A namespace MAINTAINER sees no other user's Case: same set as the ADMIN threshold.
                        entityType in OWNER_PRIVATE_ENTITY_TYPES ->
                            permissionNodeRepository.findEntitiesWhereUserIsAdminTransitive(
                                userId = userId,
                                entityLabel = entityType.label,
                            )

                        isNamespaceChildEntity(entityType) ->
                            permissionNodeRepository.findEntitiesWhereUserIsMaintainerOrAdminTransitive(
                                userId = userId,
                                entityLabel = entityType.label,
                            )

                        else ->
                            permissionNodeRepository.findEntitiesWhereUserIsMaintainerOrAdmin(
                                userId = userId,
                                entityLabel = entityType.label,
                            )
                    }
                }

                PermissionRelation.MEMBER -> {
                    if (entityType in OWNER_PRIVATE_ENTITY_TYPES) {
                        // Owner-private entities: MEMBER transitivity via namespace-MEMBER
                        // is forbidden (FR15). Use the admin-transitive query which gives
                        // direct ADMIN on entity + transitive via namespace ADMIN — the
                        // exact set a user is allowed to "see".
                        permissionNodeRepository.findEntitiesWhereUserIsAdminTransitive(
                            userId = userId,
                            entityLabel = entityType.label,
                        )
                    } else if (isNamespaceChildEntity(entityType)) {
                        permissionNodeRepository.findEntitiesWhereUserHasAccessTransitive(
                            userId = userId,
                            entityLabel = entityType.label,
                        )
                    } else {
                        permissionNodeRepository.findEntitiesWhereUserHasAccess(
                            userId = userId,
                            entityLabel = entityType.label,
                        )
                    }
                }
            }
        } catch (e: Exception) {
            logger.errorSafe(e) { "Error listing entities for user=$userId, type=$entityType, relation=$relation" }
            emptyList() // Fail-closed: return empty list on error
        }

    override fun filterVisibleIds(
        userId: String,
        entityType: EntityType,
        ids: Collection<String>,
        relation: PermissionRelation,
    ): Set<String> {
        val checkPlatform = isNamespaceChildEntity(entityType)
        return try {
            when (relation) {
                PermissionRelation.ADMIN -> {
                    when (entityType) {
                        EntityType.CASE ->
                            permissionNodeRepository.filterCaseIdsWritable(userId = userId, ids = ids)
                        else ->
                            permissionNodeRepository.filterIdsWhereUserIsAdmin(
                                userId = userId,
                                entityLabel = entityType.label,
                                ids = ids,
                                checkPlatform = checkPlatform,
                            )
                    }
                }

                PermissionRelation.MAINTAINER -> {
                    if (entityType in OWNER_PRIVATE_ENTITY_TYPES) {
                        // Owner-private entities (Case): a namespace MAINTAINER gets no access, same
                        // set as the ADMIN threshold.
                        permissionNodeRepository.filterIdsWhereUserIsAdmin(
                            userId = userId,
                            entityLabel = entityType.label,
                            ids = ids,
                            checkPlatform = checkPlatform,
                        )
                    } else {
                        permissionNodeRepository.filterIdsWhereUserIsMaintainerOrAdmin(
                            userId = userId,
                            entityLabel = entityType.label,
                            ids = ids,
                            checkPlatform = checkPlatform,
                        )
                    }
                }

                PermissionRelation.MEMBER -> {
                    if (entityType == EntityType.CASE) {
                        // A case is readable by its direct ADMIN, a namespace ADMIN or, for a project case, a member
                        // of its project (the direct edge counts only while the user is still in the project).
                        permissionNodeRepository.filterCaseIdsReadable(userId = userId, ids = ids)
                    } else if (entityType == EntityType.PROJECT) {
                        permissionNodeRepository.filterReadableProjectIds(userId = userId, ids = ids)
                    } else if (entityType in OWNER_PRIVATE_ENTITY_TYPES) {
                        // Owner-private entities (Case, FR15) — MEMBER on the namespace does NOT
                        // grant READ on children. Same rule as listEntitiesForUser:
                        // only direct relation OR transitive via namespace ADMIN counts.
                        permissionNodeRepository.filterIdsWhereUserIsAdmin(
                            userId = userId,
                            entityLabel = entityType.label,
                            ids = ids,
                            checkPlatform = checkPlatform,
                        )
                    } else {
                        // Namespace-child entities may have platform-scoped instances
                        // (namespaceId IS NULL). Use the variant query that includes a
                        // third UNION branch for those — safe because all types in
                        // isNamespaceChildEntity have namespaceId as a node property.
                        permissionNodeRepository.filterIdsWhereUserHasAccess(
                            userId = userId,
                            entityLabel = entityType.label,
                            ids = ids,
                            checkPlatform = checkPlatform,
                        )
                    }
                }
            }.toSet()
        } catch (e: Exception) {
            logger.errorSafe(e) { "Error filtering visible ids for user=$userId, type=$entityType, relation=$relation" }
            emptySet() // Fail-closed: return empty set on error
        }
    }

    // No fail-closed catch: an empty map would read as "no current relation" and turn existing members into new users.
    override fun listRelationsForUsers(
        entityType: EntityType,
        entityId: String,
        userIds: Collection<String>,
    ): Map<String, PermissionRelation> {
        if (userIds.isEmpty()) return emptyMap()
        return permissionNodeRepository
            .findRelationsForUsers(userIds, entityId, entityType.label)
            .associate { row -> row["userId"] as String to PermissionRelation.valueOf(row["relation"] as String) }
    }

    // No fail-closed catch, same reason as listRelationsForUsers: an empty map would read as "no role".
    override fun listRelationsForUser(
        userId: String,
        entityType: EntityType,
    ): Map<String, PermissionRelation> =
        permissionNodeRepository
            .findRelationsForUser(userId, entityType.label)
            .groupBy({ row -> row["entityId"] as String }, { row -> PermissionRelation.valueOf(row["relation"] as String) })
            .mapValues { (_, relations) -> relations.minBy { it.ordinal } }

    override fun applyShareBatch(
        entityType: EntityType,
        entityId: String,
        entries: List<Pair<String, PermissionRelation?>>,
    ): List<String> {
        if (entries.isEmpty()) return emptyList()
        val label = entityType.label
        val userIdsByRelation = entries.groupBy({ (_, relation) -> relation }, { (userId, _) -> userId })
        val appliedUserIds =
            userIdsByRelation
                .flatMap { (relation, userIds) ->
                    when (relation) {
                        PermissionRelation.ADMIN ->
                            permissionNodeRepository.batchSetAdminRole(
                                userIds = userIds,
                                entityId = entityId,
                                entityLabel = label,
                            )
                        PermissionRelation.MAINTAINER ->
                            permissionNodeRepository.batchSetMaintainerRole(
                                userIds = userIds,
                                entityId = entityId,
                                entityLabel = label,
                            )
                        PermissionRelation.MEMBER ->
                            permissionNodeRepository.batchSetMemberRole(
                                userIds = userIds,
                                entityId = entityId,
                                entityLabel = label,
                            )
                        null ->
                            permissionNodeRepository.batchRevoke(
                                userIds = userIds,
                                entityId = entityId,
                                entityLabel = label,
                            )
                    }
                }.distinct()

        logger.info {
            val sizes = userIdsByRelation.mapValues { (_, userIds) -> userIds.size }
            "applyShareBatch on $entityType:$entityId — " +
                "admin=${sizes[PermissionRelation.ADMIN] ?: 0}, maintainer=${sizes[PermissionRelation.MAINTAINER] ?: 0}, " +
                "member=${sizes[PermissionRelation.MEMBER] ?: 0}, " +
                "revoke=${sizes[null] ?: 0}, applied=${appliedUserIds.size}"
        }
        return appliedUserIds
    }

    /**
     * Checks if the entity type is a child of Namespace in the hierarchy.
     * These entities support transitive permissions through their parent namespace.
     *
     * [EntityType.PROMPT] and [EntityType.SKILL] are included because namespace-scoped
     * entities carry a BELONGS_TO edge to their parent Namespace and must be readable
     * by namespace MEMBERs via transitive permission (the same rule as AgentConfig, etc.).
     * [EntityType.AUTH_SETTING] follows the same rule: a namespace-shared setting is read by
     * the namespace's members and written by its admins (#1773).
     */
    private fun isNamespaceChildEntity(entityType: EntityType): Boolean =
        entityType in
            setOf(
                EntityType.CASE,
                EntityType.AGENT_CONFIG,
                EntityType.INTEGRATION_CONFIG,
                EntityType.AI_PROVIDER,
                EntityType.AI_MODEL,
                EntityType.USER_GROUP,
                EntityType.PROJECT,
                EntityType.PROMPT,
                EntityType.SCHEDULED_PROMPT,
                EntityType.SKILL,
                EntityType.AUTH_SETTING,
            )
}
