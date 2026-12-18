package io.whozoss.agentos.git

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.sdk.entity.Entity
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/**
 * The workspace allocated to one case family: a detached worktree owned by the root case and shared
 * by every descendant.
 *
 * Exactly one binding per equipped root case; ordinary families have none at all rather than a row
 * saying "no resource". The presence of a binding — never the namespace's current configuration —
 * is what makes a family equipped: enabling automation later must not retro-equip existing
 * families, and disabling it must not strip equipped ones.
 *
 * [baseSha] is frozen once, when preparation first resolves the main branch, and never
 * recomputed: a retry after a crash must reuse the same base, without
 * silently rebasing the case onto whatever was pushed meanwhile.
 *
 * [worktreePath] and [configPathInRepository] are frozen the same way, once, when the family is
 * equipped (see [GitCaseWorkspaceProvisioning]), from the namespace settings and configuration of that
 * moment. Changing the Git root or the worktrees folder of the namespace later moves no existing
 * worktree: the binding keeps pointing at where the worktree was created. A null [worktreePath] is a
 * binding created before the setting existed (legacy layout), whose worktree is `repo/` in the root
 * case's Exchange. Always go through [worktreeDirectory] rather than reading either layout by hand.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseResourceBinding(
    override val metadata: EntityMetadata = EntityMetadata(),
    /** The root case owning this workspace. Descendants resolve through it. */
    val rootCaseId: UUID,
    val namespaceId: UUID,
    /** The `GIT_REPOSITORY` configuration this workspace was provisioned from. */
    val integrationConfigId: UUID,
    val status: CaseResourceStatus = CaseResourceStatus.REQUESTED,
    /** Last observed worktree branch; null for a detached HEAD. Never controls provisioning. */
    val branchName: String? = null,
    /** Starting commit of the detached worktree, frozen at first successful resolution. */
    val baseSha: String? = null,
    /** Operator-facing failure cause; never a secret. */
    val failureReason: String? = null,
    /**
     * The Git settings frozen when the family was equipped. Null only when none could be read back:
     * the family then cannot be prepared and gets no Git tool (see [CaseResourceBindingNode]).
     */
    val settings: GitRepositorySettings? = null,
    /** The last observation of the worktree's branch and pull request. Null until first observed. */
    val summary: GitWorkspaceSummary? = null,
    val cleanupReason: String? = null,
    /** Progress of the setup command, which a retry must never replay without acknowledgement. */
    val setup: SetupState = SetupState.NOT_STARTED,
    /**
     * Absolute path of the family's worktree, outside every Exchange: `<worktrees root>/<root case id>`
     * as [GitWorkspaceLocations] computed it at allocation. Frozen, never recomputed. Null for a legacy
     * binding, whose worktree is `repo/` in the root case's Exchange; no migration moves those.
     */
    val worktreePath: String? = null,
    /**
     * The namespace's config path relative to the Git root, as it was at allocation: the empty string
     * when they are the same directory, null when the namespace had no config path (or for a legacy
     * binding). Tells where the namespace configuration lives inside the worktree. Frozen like [worktreePath].
     */
    val configPathInRepository: String? = null,
    /**
     * When the worktree was last requested again after a release. Counts as activity for the release rule,
     * so a worktree someone asked for is not released again at once; null when never restored.
     */
    val restoredAt: Instant? = null,
) : Entity {
    /**
     * The single source of truth for where this family's worktree is: [worktreePath] when the binding
     * has one, otherwise the legacy `repo/` directory of [legacyExchangeRoot], the root case's Exchange.
     * The result is not normalized: callers that hand it to Git or a process make it absolute themselves.
     */
    fun worktreeDirectory(legacyExchangeRoot: Path): Path =
        worktreePath?.let(Path::of) ?: legacyExchangeRoot.resolve(CaseWorkspace.LEGACY_REPOSITORY_DIRECTORY)

    /** A family deleted before its workspace was ever prepared: nothing on disk depends on it. */
    val removedBeforePreparation: Boolean
        get() = status == CaseResourceStatus.REMOVED && baseSha == null && setup == SetupState.NOT_STARTED

    /**
     * The user the family's service-side Git operations act for: the creator of its root case, read
     * from the audited `createdBy`. Null when the binding was created outside a user request
     * (a scheduled prompt, an agent-started case), in which case only the shared auth setting layers apply.
     */
    val familyUserId: UUID?
        get() = metadata.createdBy?.let { runCatching { UUID.fromString(it) }.getOrNull() }
}
