package io.whozoss.agentos.app

import org.springframework.boot.context.properties.ConfigurationProperties
import java.security.MessageDigest
import java.util.UUID

/**
 * Applications allowed to call integration tools directly, without an agent run.
 *
 * Bound from `agentos.apps`. An app (coday-durable, Factory, …) is a service that knows exactly which
 * tool it needs and with which payload — a Jira ticket from an incident brief, a pull request from a
 * finished branch — so going through an LLM to fill that form costs tokens and adds a way to fail.
 *
 * Each registration is a platform admin decision: the app's key and the exact tools it may call. The
 * call itself always runs **for a user** (the authenticated caller, whose integrations and credentials
 * are used) in a namespace that user can read, so an app never gets more than what that user's agents
 * could already do, and only the slice listed here.
 *
 * ```yaml
 * agentos:
 *   apps:
 *     registrations:
 *       - name: coday-durable
 *         key: ${AGENTOS_APP_CODAY_DURABLE_KEY:}
 *         tools: [ATLASSIAN__createJiraIssue, ATLASSIAN__searchJiraIssuesUsingJql]
 * ```
 */
@ConfigurationProperties(prefix = "agentos.apps")
data class AppProperties(
    val registrations: List<Registration> = emptyList(),
    /**
     * When false (trials only), an app is recognised by its name in [AppToolCallController.APP_NAME_HEADER]
     * without presenting its key, and a registration with a blank key is not disabled. Tool grants,
     * namespaces and the user's permissions still apply.
     */
    val requireKey: Boolean = true,
) {
    data class Registration(
        /** Shown in logs and in the response; also what the caller is told it was recognised as. */
        val name: String = "",
        /** Shared secret sent in [AppToolCallController.APP_KEY_HEADER]. Blank disables the registration. */
        val key: String = "",
        /** Tool names (`INTEGRATION__tool`, or `INTEGRATION__*` for all of one integration) the app may call. Empty = nothing. */
        val tools: List<String> = emptyList(),
        /** Namespaces the app may act in; empty = any namespace the calling user can read. */
        val namespaces: List<UUID> = emptyList(),
        /**
         * Whether the app may read where a case family's Git worktree is on disk
         * (`GET /api/apps/case-workspaces/{caseId}`). Only for an app sharing AgentOS' filesystem that runs
         * commands in the worktree itself, such as Factory's build and test steps.
         */
        val caseWorkspaces: Boolean = false,
    ) {
        fun grants(toolName: String): Boolean =
            tools.any { granted ->
                granted == toolName || (granted.endsWith("__*") && toolName.startsWith(granted.removeSuffix("*")))
            }

        /** The integrations the granted tools belong to, in grant order: what the app needs connected. */
        val integrations: List<String>
            get() = tools.map { it.substringBefore("__") }.filter { it.isNotBlank() }.distinct()
    }

    /**
     * The calling app: the registration whose key matches; else, when [requireKey] is off, the one named
     * [name]. `null` when nothing matches.
     */
    fun resolve(key: String?, name: String?): Registration? =
        findByKey(key)
            ?: name?.takeIf { !requireKey && it.isNotBlank() }?.let { n -> registrations.firstOrNull { it.name == n } }

    /** The registration whose key matches, compared in constant time; `null` for a blank or unknown key. */
    fun findByKey(key: String?): Registration? {
        if (key.isNullOrBlank()) return null
        val presented = key.toByteArray()
        return registrations.firstOrNull { registration ->
            registration.name.isNotBlank() &&
                registration.key.isNotBlank() &&
                MessageDigest.isEqual(registration.key.toByteArray(), presented)
        }
    }
}
