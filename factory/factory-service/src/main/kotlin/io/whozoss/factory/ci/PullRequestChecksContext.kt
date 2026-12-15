package io.whozoss.factory.ci

/**
 * Trusted Factory identifiers of the run: they let the check read the run workspace through AgentOS when it is not
 * mounted locally, and resolve the GitHub key of the run's workstream ([organizationId], [workstreamId]).
 */
data class PullRequestChecksContext(
    val namespaceId: String?,
    val rootCaseId: String?,
    val actorId: String?,
    val organizationId: String? = null,
    val workstreamId: String? = null,
)
