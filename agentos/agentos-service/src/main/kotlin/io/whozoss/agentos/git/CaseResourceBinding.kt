package io.whozoss.agentos.git

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.sdk.entity.Entity
import io.whozoss.agentos.sdk.entity.EntityMetadata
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
) : Entity {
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
