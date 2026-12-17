package io.whozoss.agentos.configAgent

/** The user's role in a namespace, as `AGENTOS_CONFIG__read` reports it. */
enum class NamespaceRole {
    /** Administers the namespace: a direct ADMIN relation, or any super-admin. */
    ADMIN,

    /** Configures the namespace (Namespace MAINTAIN) without administering it. */
    MAINTAINER,

    /** A direct MEMBER relation: Namespace READ only. */
    MEMBER,

    NONE,
}
