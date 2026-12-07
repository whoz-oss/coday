package io.whozoss.factory.ci

/** Trusted Factory identifiers used to read the run workspace through AgentOS when it is not mounted locally. */
data class PullRequestChecksContext(val namespaceId: String?, val rootCaseId: String?, val actorId: String?)
