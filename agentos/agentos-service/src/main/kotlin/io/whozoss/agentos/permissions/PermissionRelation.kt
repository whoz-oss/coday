package io.whozoss.agentos.permissions

/**
 * Represents the type of permission relationship between a user and an entity.
 * The entity graph these relations live in is described in `agentos/docs/study/entity-schema.md`.
 *
 * **Single-relation invariant**: a user holds AT MOST ONE of `[:ADMIN]`/`[:MAINTAINER]`/`[:MEMBER]` per
 * entity — the relation is a role, not a capability stack. Role changes swap the edge type; they never
 * stack edges. Every write path upholds this: `batchSetAdminRole`/`batchSetMaintainerRole`/
 * `batchSetMemberRole` swap atomically, and `createAdminPermission`/`createMaintainerPermission`/
 * `createMemberPermission` delete the other two edges before merging theirs.
 *
 * **The roles form a ladder, ADMIN > MAINTAINER > MEMBER**: a stronger relation supersedes the weaker ones
 * and needs no parallel edge — membership/READ checks traverse `[:ADMIN|MAINTAINER|MEMBER]` and
 * MAINTAIN checks `[:ADMIN|MAINTAINER]` (e.g. `hasMemberOrAdminPermission`, `hasMaintainerOrAdminPermission`,
 * `filterIdsWhereUserHasAccess`). [Action.minimumRelation] maps each action to its threshold.
 *
 * **MAINTAINER exists on Namespace entities only.** Cases and user groups keep ADMIN/MEMBER, and a namespace
 * MAINTAINER gets no transitive access to owner-private entities (Cases). `PermissionServiceImpl` rejects a
 * MAINTAINER grant on any other entity type with a 422 before any write.
 *
 * The relation passed to a method is interpreted per method intent:
 * - threshold checks (`hasPermission`, `filterVisibleIds`, `listEntitiesForUser`): "at least this relation" —
 *   stronger ones pass;
 * - role-exact operations (`listUsersWithPermission`, `revokePermission`, grants): "exactly this role" —
 *   the other roles are excluded.
 *
 * Neo4j cannot enforce relationship exclusivity with a constraint, so some readers defensively
 * collapse a hypothetical multi-edge state (the strongest wins); that is belt-and-braces, not the model.
 * Declaration order is the strength order, strongest first: `minBy ordinal` ([Neo4jPermissionRepository]) and
 * `asReversed()` (`resolveMembers`) rely on it.
 */
enum class PermissionRelation {
    /**
     * Admin relationship - grants full access (READ, MAINTAIN, WRITE, DELETE) to the entity
     * and all its child entities through transitive permissions.
     */
    ADMIN,

    /**
     * Maintainer relationship (namespaces only) - grants READ and MAINTAIN to the namespace and its
     * child entities through transitive permissions, but not WRITE/DELETE, and no access to owner-private
     * children such as other users' Cases.
     */
    MAINTAINER,

    /**
     * Member relationship - grants limited access (READ only) to the entity
     * and its child entities through transitive permissions.
     */
    MEMBER,
}
