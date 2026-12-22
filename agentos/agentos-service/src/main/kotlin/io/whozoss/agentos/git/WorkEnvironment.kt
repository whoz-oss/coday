package io.whozoss.agentos.git

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.sdk.entity.Entity
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.nio.file.Path
import java.util.UUID

/**
 * A working directory on the code of a namespace, built from its root by the namespace recipe, with its own
 * lifecycle. Cases use it through [io.whozoss.agentos.caseFlow.Case.environmentId]; the namespace root is the
 * default environment and has no row.
 *
 * Today every environment is a detached Git worktree allocated for one root case, shared by that case and all
 * its descendants. The presence of the row, never the namespace's current configuration, is what makes a case
 * family equipped: enabling automation later must not retro-equip existing families, and disabling it must not
 * strip equipped ones.
 *
 * ## Identity
 *
 * [id] (`metadata.id`) is THE storage key: the worktree path `<worktrees root>/<id>`, Git's registration
 * `worktrees/<id>`, the refs `refs/agentos/{base,observed,retained}/<id>`, the workspace support directory, the
 * set-aside checkouts and the lifecycle locks are all derived from it. An environment created by allocating a
 * workspace for a root case takes that case's id as its own, so what existed before environments did keeps its
 * names byte for byte.
 *
 * ## Frozen at allocation
 *
 * [baseSha] is frozen once, when preparation first resolves the main branch, and never recomputed: a retry
 * after a crash must reuse the same base, without silently rebasing the case onto whatever was pushed meanwhile.
 *
 * [worktreePath] and [configPathInRepository] are frozen the same way, once, when the environment is allocated
 * (see [GitCaseWorkspaceProvisioning]), from the namespace settings and configuration of that moment. Changing
 * the Git root or the worktrees folder of the namespace later moves no existing worktree. A null [worktreePath]
 * is an environment created before the setting existed (legacy layout), whose worktree is `repo/` in the
 * Exchange of [createdForCaseId]. Always go through [worktreeDirectory] rather than reading either layout by
 * hand.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class WorkEnvironment(
    /** [Entity.id] is the id of the environment, see the class documentation. */
    override val metadata: EntityMetadata = EntityMetadata(),
    val namespaceId: UUID,
    /** Shown to people choosing an environment; by default the title of the case it was created for. */
    val name: String = defaultName(metadata.id),
    /** Frozen at allocation. */
    val method: BuildMethod = BuildMethod.WORKTREE,
    /**
     * The root case this environment was allocated for.
     *
     * Transitional, see #2242: removed once rights and the UI no longer go through the case. It is used only for
     * the rights (still checked on this case, see [CaseWorkspaceAccess]), for the legacy layout `repo/` in this
     * case's Exchange, and for the `rootCaseId` of the workspace view that the UI reads. Never as a storage key.
     */
    val createdForCaseId: UUID,
    /** The `GIT_REPOSITORY` configuration this environment was provisioned from. */
    val integrationConfigId: UUID,
    val status: CaseResourceStatus = CaseResourceStatus.REQUESTED,
    /** Last observed worktree branch; null for a detached HEAD. Never controls provisioning. */
    val branchName: String? = null,
    /** Starting commit of the detached worktree, frozen at first successful resolution. */
    val baseSha: String? = null,
    /** Operator-facing failure cause; never a secret. */
    val failureReason: String? = null,
    /**
     * The Git settings frozen when the environment was allocated. Null only when none could be read back:
     * the environment then cannot be prepared and gives its cases no Git tool (see [WorkEnvironmentNode]).
     */
    val settings: GitRepositorySettings? = null,
    /** The last observation of the worktree's branch and pull request. Null until first observed. */
    val summary: GitWorkspaceSummary? = null,
    val cleanupReason: String? = null,
    /** Progress of the setup command, which a retry must never replay without acknowledgement. */
    val setup: SetupState = SetupState.NOT_STARTED,
    /**
     * Absolute path of the worktree, outside every Exchange: `<worktrees root>/<id>` as [GitWorkspaceLocations]
     * computed it at allocation. Frozen, never recomputed. Null for a legacy environment, whose worktree is
     * `repo/` in the Exchange of [createdForCaseId]; no migration moves those.
     */
    val worktreePath: String? = null,
    /**
     * The namespace's config path relative to the Git root, as it was at allocation: the empty string
     * when they are the same directory, null when the namespace had no config path (or for a legacy
     * environment). Tells where the namespace configuration lives inside the worktree. Frozen like [worktreePath].
     */
    val configPathInRepository: String? = null,
) : Entity {
    /**
     * The single source of truth for where this environment's worktree is: [worktreePath] when it has one,
     * otherwise the legacy `repo/` directory of [legacyExchangeRoot], the Exchange of [createdForCaseId].
     * The result is not normalized: callers that hand it to Git or a process make it absolute themselves.
     */
    fun worktreeDirectory(legacyExchangeRoot: Path): Path = worktreeDirectory { legacyExchangeRoot }

    /** Same rule, for a caller that only wants to read the legacy Exchange when the layout needs it. */
    fun worktreeDirectory(legacyExchangeRoot: () -> Path): Path =
        worktreePath?.let(Path::of) ?: legacyExchangeRoot().resolve(CaseWorkspace.LEGACY_REPOSITORY_DIRECTORY)

    /** An environment deleted before it was ever prepared: nothing on disk depends on it. */
    val removedBeforePreparation: Boolean
        get() = status == CaseResourceStatus.REMOVED && baseSha == null && setup == SetupState.NOT_STARTED

    /**
     * The user the environment's service-side Git operations act for: the creator of the case it was allocated
     * for, read from the audited `createdBy`. Null when it was created outside a user request (a scheduled
     * prompt, an agent-started case), in which case only the shared auth setting layers apply.
     */
    val creatorUserId: UUID?
        get() = metadata.createdBy?.let { runCatching { UUID.fromString(it) }.getOrNull() }

    companion object {
        const val MAX_NAME_LENGTH = 120

        /**
         * The environment allocated for [case], the only way this version creates one: it takes the id of the case and
         * records it as [createdForCaseId]. Everything on disk (worktree path, Git registration, refs, support
         * directory, lock) is derived from [id], so the pair is an invariant of an allocation, held here and not by
         * each caller. Migrated environments hold it too, by construction of the migration.
         */
        fun allocatedFor(
            case: Case,
            integrationConfigId: UUID,
            settings: GitRepositorySettings,
            locations: GitWorkspaceLocations,
        ): WorkEnvironment {
            val id = case.id
            return WorkEnvironment(
                metadata = EntityMetadata(id = id),
                namespaceId = case.namespaceId,
                name = defaultName(id, case.title),
                method = BuildMethod.WORKTREE,
                createdForCaseId = id,
                integrationConfigId = integrationConfigId,
                status = CaseResourceStatus.REQUESTED,
                settings = settings,
                // One source: the path is derived from the very id the environment gets.
                worktreePath = locations.worktreeOf(id).toString(),
                configPathInRepository = locations.configPathInRepository,
            )
        }

        /** The title of the case the environment is created for, cut; without a usable title, `Environment <8 first chars of id>`. */
        fun defaultName(
            id: UUID,
            caseTitle: String? = null,
        ): String = caseTitle?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_NAME_LENGTH) ?: "Environment ${id.toString().take(8)}"
    }
}
