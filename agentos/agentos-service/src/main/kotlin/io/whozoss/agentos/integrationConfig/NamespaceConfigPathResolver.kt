package io.whozoss.agentos.integrationConfig

import io.whozoss.agentos.agent.AgentExecutionContext

/**
 * What `{{NAMESPACE_CONFIG_PATH}}` stands for on one agent run.
 *
 * The token is substituted per run by [NamespaceConfigPathRunIntegration], which asks this port instead
 * of reading the namespace itself: the answer is the one thing that is allowed to vary with the run.
 * [DefaultNamespaceConfigPathResolver] answers the `configPath` of the namespace, the same value for every
 * case. An implementation that knows the case, for instance one pointing the token at the case's Git
 * worktree, replaces it as the `@Primary` bean and may keep the default as a delegate (injected by class)
 * for the runs it does not specialise. Nothing else changes: the customizer, the order and the
 * unavailability handling stay as they are.
 *
 * ## Cost
 *
 * [resolve] is only called when at least one integration config of the run actually carries the token, so
 * an implementation may read the database. It is called at most once per resolution of an agent's
 * integrations, never once per config.
 */
interface NamespaceConfigPathResolver {
    /**
     * The value of the token for the run described by [context] (namespace, case, user), or
     * [NamespaceConfigPathResolution.Unavailable] when there is none.
     *
     * Must not throw for an expected absence (no `configPath`, a workspace not ready): an exception
     * here aborts the resolution of every agent of the namespace, since the customizer is handed every
     * integration config of the namespace and not only the ones the agent declares.
     */
    fun resolve(context: AgentExecutionContext): NamespaceConfigPathResolution
}

/** The answer of a [NamespaceConfigPathResolver]. */
sealed interface NamespaceConfigPathResolution {
    /** The token stands for [path], substituted textually and never normalized. */
    data class Resolved(
        val path: String,
    ) : NamespaceConfigPathResolution

    /**
     * The token stands for nothing on this run, and every integration carrying it is left out of the run.
     * [reason] is for the logs only: it never reaches the model or the case.
     */
    data class Unavailable(
        val reason: String,
    ) : NamespaceConfigPathResolution
}
