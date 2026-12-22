package io.whozoss.agentos.git

import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseWorkspaceProvisioning
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.namespace.NamespaceService
import mu.KLogging
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.dao.OptimisticLockingFailureException
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Decides, at creation time, whether a case starts a work environment of its own.
 *
 * Only a **root** case can. A sub-case never allocates anything: it starts in its parent's environment (the case
 * service copies [Case.environmentId]), so the whole family shares one branch and one worktree. That is also why
 * the decision is taken here and persisted as an environment rather than re-derived later from the namespace's
 * configuration: re-deriving would make the automation switch retroactive in both directions.
 *
 * The namespace's automation decides; the creator can only decline it, never equip a root case the
 * namespace would not. A creator who requires the worktree gets it, or the creation is refused:
 * the case is never silently made without it.
 *
 * "The namespace's automation" is [WorktreeAutomation], not the stored switch alone: a namespace with
 * the switch on and no Git root path ([GitRepositoryIntegration.PARAM_GIT_ROOT_PATH]) equips nothing,
 * since a worktree has nowhere to be placed from and that path has no default. Such a creation is
 * logged, and refused with a conflict when the creator required a worktree. Environments already
 * allocated are untouched: a case is equipped by its environment, never by the namespace's settings.
 *
 * Allocation also decides, once, where the worktree goes: [GitWorkspaceLocations] resolves the frozen
 * settings against the namespace's **current** config path, and the environment stores the result
 * ([WorkEnvironment.worktreePath], [WorkEnvironment.configPathInRepository]). Nothing recomputes
 * it afterwards, so later changes to the Git root, the worktrees folder or the config path move no
 * existing worktree. If the namespace's config path no longer fits the Git root, the creation is
 * refused like any other invalid namespace Git setting: only an admin can fix it. Only the expressions
 * are resolved here; that the Git root holds a `.git` was checked when the settings were saved.
 *
 * The environment takes the id of the case it is allocated for, which is what keeps the path, the Git
 * registration and the refs of the worktree named after that case, as they were before environments existed.
 *
 * This records the intent only. Cloning, worktree creation and setup happen in
 * [CaseWorktreeProvisioner], driven separately, so creating a case stays fast and a failed
 * preparation never turns into a failure to create the conversation. Invalid namespace settings do
 * refuse a root case that automation should equip: it could never be equipped later, and
 * only a namespace admin can fix them.
 *
 * Installed only with `agentos.git.workspaces.enabled`. No environment is allocated while the worker is
 * disabled: nothing would prepare it, and the turns of its cases would wait forever.
 */
@Component
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class GitCaseWorkspaceProvisioning(
    private val associationService: GitRepositoryAssociationService,
    private val environmentService: WorkEnvironmentService,
    private val gitAvailability: GitAvailability,
    private val worker: ObjectProvider<CaseWorkspaceWorker>,
    private val namespaceService: NamespaceService,
) : CaseWorkspaceProvisioning {
    override fun <T> aroundCreation(
        case: Case,
        worktree: Boolean?,
        action: () -> T,
    ): T {
        if (case.parentCaseId != null || worktree == false) return action()
        val automation = associationService.worktreeAutomation(case.namespaceId)
        if (worktree == true) requireWorktreePossible(automation)
        if (automation == WorktreeAutomation.MISSING_GIT_ROOT) {
            logger.warn {
                "Case ${case.id} gets no worktree: namespace ${case.namespaceId} has worktree automation on " +
                    "but no '${GitRepositoryIntegration.PARAM_GIT_ROOT_PATH}' set"
            }
        }
        // Only a namespace that equips new cases has settings to freeze: creations elsewhere never wait.
        return if (automation == WorktreeAutomation.ENABLED) {
            WorkspaceLifecycleLocks.withNamespace(case.namespaceId, action)
        } else {
            action()
        }
    }

    override fun allocateEnvironment(
        case: Case,
        worktree: Boolean?,
    ): UUID? {
        if (case.parentCaseId != null || worktree == false) return null
        // Equip only a creation that [aroundCreation] serialized with settings saves. Taking the lock
        // now, inside the case write, could deadlock with a save waiting for that write's database lock.
        return if (WorkspaceLifecycleLocks.holdsNamespace(case.namespaceId)) {
            allocate(case, required = worktree == true)
        } else {
            check(worktree != true) { "Case ${case.id} requires a worktree but was not created through aroundCreation" }
            null
        }
    }

    /** Refuses a required worktree before the case is written when this instance or namespace cannot create it. */
    private fun requireWorktreePossible(automation: WorktreeAutomation) {
        val reason =
            when {
                !gitAvailability.isAvailable() -> "Git is not available on this instance"
                worker.getIfAvailable() == null -> "the Git worker is disabled on this instance"
                automation == WorktreeAutomation.DISABLED -> NAMESPACE_WITHOUT_WORKTREES
                automation == WorktreeAutomation.MISSING_GIT_ROOT -> NAMESPACE_WITHOUT_GIT_ROOT
                else -> null
            }
        reason?.let { throw ConflictException("$WORKTREE_REFUSED: $it") }
    }

    private fun allocate(
        case: Case,
        required: Boolean,
    ): UUID? {
        val settings = equippingSettings(case)
        // A settings save this creation waited for may have turned automation off.
        if (settings == null && required) throw ConflictException("$WORKTREE_REFUSED: $NAMESPACE_WITHOUT_WORKTREES")
        return settings?.let {
            val locations = locationsOf(case, it)
            val environment = createEnvironment(WorkEnvironment.allocatedFor(case, it.configId, it, locations))
            logger.info {
                "Case ${case.id} equipped with work environment ${environment.id} at ${environment.worktreePath} (title '${case.title}')"
            }
            environment.id
        }
    }

    /**
     * Writes [environment], whose id is the id of the case being created. A taken id is a conflict, as it is for the
     * case itself: the read is done here, only when an environment is really allocated, and a violation of the unique
     * id (a concurrent creation, or the read racing a write) is mapped to the same answer. The write is part of the
     * transaction that creates the case, so a failure of the case write rolls it back.
     */
    private fun createEnvironment(environment: WorkEnvironment): WorkEnvironment {
        if (environmentService.findByIds(listOf(environment.id), withRemoved = true).isNotEmpty()) throw duplicate(environment.id, null)
        return try {
            environmentService.create(environment)
        } catch (e: DataIntegrityViolationException) {
            throw duplicate(environment.id, e)
        } catch (e: OptimisticLockingFailureException) {
            throw duplicate(environment.id, e)
        }
    }

    private fun duplicate(
        id: UUID,
        cause: Throwable?,
    ) = ConflictException("Duplicate entity id: $id", cause)

    /**
     * Where [case]'s worktree goes, from the frozen [settings] and the namespace's config path as it is now.
     * A namespace whose config path no longer sits inside the Git root is invalid like any other namespace
     * Git setting, for the admin to fix.
     */
    private fun locationsOf(
        case: Case,
        settings: GitRepositorySettings,
    ): GitWorkspaceLocations =
        try {
            val gitRootPath =
                settings.gitRootPath
                    ?: throw BadRequestException("'${GitRepositoryIntegration.PARAM_GIT_ROOT_PATH}' is not set")
            GitWorkspaceLocations.resolve(gitRootPath, settings.worktreesPath, namespaceService.findById(case.namespaceId)?.configPath)
        } catch (e: BadRequestException) {
            throw ConflictException(
                "The namespace Git settings are invalid (${e.message}): " +
                    "a namespace admin must fix them before new conversations can start",
                e,
            )
        }

    /** The settings a new root case is equipped with, or null when this instance or namespace equips nothing. */
    private fun equippingSettings(case: Case): GitRepositorySettings? =
        when {
            // Without the GIT plugin no new environment is allocated; existing ones keep working.
            !gitAvailability.isAvailable() -> {
                null
            }

            worker.getIfAvailable() == null -> {
                // Allocation only runs where automation is on: this case would have been equipped.
                logger.warn { "Case ${case.id} not equipped: Git workspaces are enabled but the Git worker is disabled" }
                null
            }

            else -> {
                automaticSettings(case)
            }
        }

    /** The settings automation equips [case] with. Invalid ones are the admin's to fix, not the caller's. */
    private fun automaticSettings(case: Case): GitRepositorySettings? =
        try {
            associationService.findAutomaticSettings(case.namespaceId)
        } catch (e: BadRequestException) {
            throw ConflictException(
                "The namespace Git settings are invalid (${e.message}): " +
                    "a namespace admin must fix them before new conversations can start",
                e,
            )
        }

    companion object : KLogging() {
        private const val WORKTREE_REFUSED = "Cannot create a worktree for this case"
        private const val NAMESPACE_WITHOUT_WORKTREES = "its namespace does not create worktrees"
        private const val NAMESPACE_WITHOUT_GIT_ROOT = "the namespace has no Git root path"
    }
}
