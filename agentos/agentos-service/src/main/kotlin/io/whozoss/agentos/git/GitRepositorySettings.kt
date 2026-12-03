package io.whozoss.agentos.git

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.util.UUID

/**
 * The Git association of one namespace, parsed and validated from its `GIT_REPOSITORY`
 * configuration row.
 *
 * This is the only shape the provisioning code reads. It deliberately carries no secret: the
 * service account secret is resolved from [serviceAuthSettingName] at the moment it is needed, so
 * it never enters a snapshot, a log line or a persisted binding.
 *
 * A copy is frozen as JSON on each equipped family's binding. A field added later therefore needs a
 * default value, and a field is never renamed: bindings written before the change must still read.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class GitRepositorySettings(
    /** Id of the backing `GIT_REPOSITORY` configuration row. */
    val configId: UUID,
    val namespaceId: UUID,
    val repositoryUrl: String,
    val mainBranch: String,
    /**
     * Legacy reference: UUID of the namespace-shared AuthSetting used for every Git operation.
     * Null once the association names its setting ([serviceAuthSettingName]).
     */
    val serviceAuthSettingId: UUID?,
    /**
     * Whether a new root case is equipped with its own detached worktree.
     *
     * Read once, when a root case is created, then persisted on that family's binding. Flipping it
     * later never re-equips existing families nor strips equipped ones.
     */
    val autoWorktreeForRootCases: Boolean,
    /** Optional setup command executed inside a new worktree before it is marked ready. */
    val setupCommand: String?,
    /**
     * Name of the AuthSetting used for every Git operation, resolved like an integration's
     * `authSettingName`. Exactly one of this and [serviceAuthSettingId] is set, and the name wins
     * when both are. Snapshots frozen before this field existed carry only the id and read unchanged.
     */
    val serviceAuthSettingName: String? = null,
    /**
     * Raw expression of the Git root of the main clone: an absolute path, or one starting with
     * `{{NAMESPACE_CONFIG_PATH}}`. Never computed, and kept unresolved: [GitWorkspaceLocations] resolves
     * it against the namespace's config path when it is needed. Null while the admin has not set it,
     * in which case no new case is equipped. Snapshots frozen before this field existed read null.
     */
    val gitRootPath: String? = null,
    /**
     * Raw expression of the folder that holds the case worktrees, same syntax as [gitRootPath].
     * Null means the default derived from the Git root. Snapshots frozen before this field read null.
     */
    val worktreesPath: String? = null,
)
