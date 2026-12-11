package io.whozoss.agentos.sdk.api.exchange

/**
 * Scope of an exchange file: case-private, shared by a project, or shared across a namespace.
 */
enum class ExchangeScope {
    /** Files private to a single case (`<mountRoot>/<namespaceId>/cases/<caseId>`). */
    CASE,

    /** Files shared across a namespace (`<mountRoot>/<namespaceId>/shared`). */
    NAMESPACE,

    /** Files shared by the members of a project (`<mountRoot>/<namespaceId>/projects/<projectId>/shared`). */
    PROJECT,
}
