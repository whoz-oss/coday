package io.whozoss.agentos.agent

/**
 * The order the [RunIntegrationCustomizer] beans are folded in, pinned rather than left to the bean
 * scan because one combination makes it observable.
 *
 * A `GIT` config whose parameters carry an exchange token, on a family whose workspace is not
 * usable yet: [io.whozoss.agentos.git.GitToolsRunIntegration] raises a `ConflictException` from
 * `requireUsable()`, while [io.whozoss.agentos.exchange.ExchangePathRunIntegration] drops the
 * config and lets the resolution succeed. Git runs first, so that case keeps answering the 409 it
 * answered before the tokens existed.
 */
object RunIntegrationCustomizerOrder {
    /** Binds the `GIT` integration to the family's worktree. */
    const val GIT_TOOLS: Int = 100

    /**
     * Resolves `{{NAMESPACE_CONFIG_PATH}}` in every integration's parameters. After the `GIT` binding and
     * before the exchange paths. Nothing depends on it for the tokens themselves, which are disjoint, but
     * the `GIT` customizer overwrites the parameters it owns on `GIT` configs, so running after it means a
     * token it did not write is expanded from what it left; and the exchange tokens, which can drop an
     * integration on a permission, run on configs whose config path token is already settled.
     */
    const val NAMESPACE_CONFIG_PATH: Int = 150

    /** Resolves the exchange path tokens in every integration's parameters. */
    const val EXCHANGE_PATHS: Int = 200

    /** Resolves the user's external identity after exchange paths and before environment tokens. */
    const val USER_EXTERNAL_ID: Int = 250

    /**
     * Resolves the operator-declared environment tokens (`{{FACTORY_URL}}`...) in every integration's
     * parameters. After the exchange paths, but nothing depends on it: the values are controlled by the
     * operator, so they can neither spell an exchange token nor depend on what a customizer wrote, and
     * no exchange path can spell a declared token.
     */
    const val ENVIRONMENT_TOKENS: Int = 300
}
