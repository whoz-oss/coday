package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.user.UserService
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The people who read a case, as far as bringing one case into another is concerned.
 *
 * Namespace administrators and super-admins are left out of every audience: they reach every case of their namespace
 * or instance without being part of any audience, so counting them would make every case look shared with them.
 */
sealed interface Audience {
    /**
     * Exactly these users (by id): the direct members of a namespace-level case, guests included.
     *
     * @param userIds The members, administrators left out. May be empty: a case only an administrator works in.
     * @param resolved False when no relation at all was found on the case. A real case always has its creator, so this
     *   is a lookup that failed or a case that was never granted: it is never taken for "nobody reads it".
     */
    data class Users(
        val userIds: Set<String>,
        val resolved: Boolean = true,
    ) : Audience

    /**
     * Whoever holds a relation on the project, guests included. Kept as the scope it is: the people are looked up only
     * when a comparison needs them, and two cases of one project share this audience without any lookup.
     */
    data class ProjectMembers(
        val projectId: UUID,
        val namespaceId: UUID,
    ) : Audience
}

/** Where the content of cases is about to go: the case an agent is running in. */
interface CaseDestination {
    /** Whether the content of [source] may be brought here: every reader of this destination also reads [source]. */
    fun accepts(source: Case): Boolean
}

/**
 * Decides whether what happens in one case may be carried into another.
 *
 * The rule compares people, not counts: the content of a **source** case may flow into a **target** case only if every
 * reader of the target is also a reader of the source (`readers(target) ⊆ readers(source)`). One reader of the target
 * who cannot read the source is enough to refuse, because they would read it there. A source read by more people than
 * the target may therefore be brought into it; a source read by fewer, or by other people, may not.
 *
 * Readers of a namespace-level case are its direct members (ADMIN or MEMBER, guests included). Readers of a project
 * case are the members of its project: a direct relation on the case counts only while its holder is still in the
 * project, so the project audience already covers them. The visibility of a project decides who sees that it exists,
 * never who reads its content, so it plays no part here.
 *
 * Namespace administrators and super-admins are left out on both sides. On the target side they are removed, because
 * they read every source anyway. On the source side nothing needs removing: an administrator left out of the target
 * cannot make the test fail, and one more reader of the source only helps it.
 *
 * Fail-closed: the permission lookups answer an empty list when they fail, so an audience in which no relation at all
 * was found is refused, on either side, instead of being read as "nobody".
 *
 * Like the other services used by the `CASE` tools, it injects repositories and services that do not depend on
 * `CaseService`, so that it closes no dependency cycle through the tool registry.
 */
@Component
class CaseAudience(
    private val caseRepository: CaseRepository,
    private val permissionService: PermissionService,
    private val userService: UserService,
) {
    /**
     * The readers of [case], administrators left out: its direct members, or its project for a project case (no lookup
     * of the people then).
     */
    fun readersOf(case: Case): Audience =
        when (val audience = rawReadersOf(case)) {
            is Audience.Users -> audience.copy(userIds = withoutAdmins(case.namespaceId, audience.userIds))
            is Audience.ProjectMembers -> audience
        }

    /** Whether the content of [source] may be brought into [target]. */
    fun mayFlowInto(
        source: Case,
        target: Case,
    ): Boolean = destinationOf(target).accepts(source)

    /**
     * The destination that is the case [target]. Its own readers are resolved once, however many sources are checked
     * against it, and each source is decided once.
     */
    fun destinationOf(target: Case): CaseDestination = Restricted(target)

    /**
     * The destination that is the case [targetCaseId]. Without a case (a tool run outside any case) there is nobody to
     * protect and everything is accepted. A case that cannot be found accepts nothing: what cannot be looked up is
     * not assumed to be public.
     */
    fun destinationOfCaseId(targetCaseId: UUID?): CaseDestination =
        when (targetCaseId) {
            null -> ACCEPTS_ALL
            else -> caseRepository.findByIds(listOf(targetCaseId)).firstOrNull()?.let { destinationOf(it) } ?: ACCEPTS_NONE
        }

    /** The readers of [case] as the permission graph gives them, administrators included. */
    private fun rawReadersOf(case: Case): Audience =
        when (val projectId = case.projectId) {
            null -> {
                val related = relatedUsers(EntityType.CASE, case.id)
                Audience.Users(related, resolved = related.isNotEmpty())
            }
            else -> Audience.ProjectMembers(projectId, case.namespaceId)
        }

    private fun relatedUsers(
        type: EntityType,
        id: UUID,
    ): Set<String> = permissionService.listUsersWithPermission(type, id.toString(), null).toSet()

    /** [userIds] without the administrators of the namespace and the super-admins: they read it all anyway. */
    private fun withoutAdmins(
        namespaceId: UUID,
        userIds: Set<String>,
    ): Set<String> {
        if (userIds.isEmpty()) return userIds
        val namespaceAdmins =
            permissionService
                .listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN)
                .toSet()
        val candidates = (userIds - namespaceAdmins).mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
        val superAdmins = userService.findByIds(candidates).filter { it.isAdmin }.map { it.id.toString() }.toSet()
        return userIds - namespaceAdmins - superAdmins
    }

    /** The users of an audience, and whether they could be found at all. */
    private data class People(
        val userIds: Set<String>,
        val resolved: Boolean,
    )

    private inner class Restricted(
        private val target: Case,
    ) : CaseDestination {
        private val targetAudience = rawReadersOf(target)
        private val projectPeople = ConcurrentHashMap<UUID, People>()
        private val verdicts = ConcurrentHashMap<UUID, Boolean>()

        /** The readers of the target that the test is about: administrators left out. */
        private val targetPeople: People by lazy {
            val people = people(targetAudience)
            people.copy(userIds = withoutAdmins(target.namespaceId, people.userIds))
        }

        /** Memoised per source: a search asks about the root and every member of a tree, each at most once. */
        override fun accepts(source: Case): Boolean = verdicts[source.id] ?: decide(source).also { verdicts[source.id] = it }

        private fun decide(source: Case): Boolean {
            if (source.id == target.id) return true
            val sourceAudience = rawReadersOf(source)
            return when {
                // The same project: the same people, nothing to look up.
                targetAudience is Audience.ProjectMembers && sourceAudience == targetAudience -> true
                !targetPeople.resolved -> false
                else ->
                    people(sourceAudience).let { allowed ->
                        allowed.resolved && targetPeople.userIds.all { it in allowed.userIds }
                    }
            }
        }

        private fun people(audience: Audience): People =
            when (audience) {
                is Audience.Users -> People(audience.userIds, audience.resolved)
                is Audience.ProjectMembers ->
                    projectPeople.getOrPut(audience.projectId) {
                        val related = relatedUsers(EntityType.PROJECT, audience.projectId)
                        People(related, resolved = related.isNotEmpty())
                    }
            }
    }

    private companion object {
        val ACCEPTS_ALL =
            object : CaseDestination {
                override fun accepts(source: Case) = true
            }
        val ACCEPTS_NONE =
            object : CaseDestination {
                override fun accepts(source: Case) = false
            }
    }
}
