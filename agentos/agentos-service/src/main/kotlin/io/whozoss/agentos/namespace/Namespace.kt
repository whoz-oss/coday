package io.whozoss.agentos.namespace

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegation
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegationMode
import io.whozoss.agentos.sdk.api.namespace.AdminCaseListing
import io.whozoss.agentos.sdk.entity.Entity
import io.whozoss.agentos.sdk.entity.EntityMetadata

/**
 * Model representing a namespace — the top-level organizational unit.
 *
 * A namespace groups cases together and corresponds to a logical domain or project scope.
 *
 * [configPath] is an optional filesystem path pointing to a directory that contains
 * base configuration for this namespace (agent definitions, tool configs, etc.).
 * Analogous to `projectPath` in Coday: it tells the filesystem plugin where to resolve
 * namespace-scoped resources. When absent, no filesystem-based configuration is loaded.
 *
 * [defaultAgentName] is the logical name of the agent to invoke when no explicit
 * `@mention` is present in a user message. Resolved at runtime by [AgentService]
 * via name matching against [AgentConfig] entries in this namespace. When null,
 * sending a message without an `@mention` produces an explicit error rather than
 * silently routing to an arbitrary agent.
 *
 * Implements Entity for standard CRUD operations.
 * No parent entity — namespaces are root-level.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class Namespace(
    override val metadata: EntityMetadata = EntityMetadata(),
    val name: String,
    val description: String? = null,
    val configPath: String? = null,
    val externalId: String? = null,
    val defaultAgentName: String? = null,
    /**
     * Namespace-level default for the run cost threshold, applicable to all cases in this
     * namespace.
     *
     * **`null` means "inherit from the platform default", never "no limit" or "zero".**
     */
    val runCostThreshold: Double? = null,
    /**
     * Optional absolute path replacing the default namespace-shared exchange directory
     * (`<mountRoot>/<namespaceId>/shared`). Resolved by
     * [io.whozoss.agentos.exchange.ExchangeStorageService.namespaceRoot], so the REST endpoints, the
     * agent file tools and the `{{NAMESPACE_EXCHANGE}}` token all follow it. Containment, symlink,
     * reserved-entry and deny-pattern rules are unchanged, only the root moves. Only a super-admin
     * may set or change it (see [NamespaceController]). Null keeps the default location.
     */
    val sharedExchangePath: String? = null,
    /**
     * Namespace-level override of the maximum number of tool rounds of one agent run
     * (`agentos.limits.agent-max-iterations` at platform level).
     *
     * **`null` means "inherit from the platform default"**, never "no limit". Read when an agent
     * is built, so a change applies from the next run on, never during one.
     */
    val maxToolRounds: Int? = null,
    /**
     * Which cases the administrators of this namespace see in their case list: their own, their own with a
     * switch to all, or all.
     *
     * **`null` means "inherit the platform default"** (`agentos.case.admin-case-listing-default`, OWN unless
     * configured), see [NamespaceService.resolveAdminCaseListing]. It only drives the list the UI shows:
     * who may read which case, and `GET /api/cases/by-parentId/{parentId}`, are not affected.
     */
    val adminCaseListing: AdminCaseListing? = null,
    /**
     * Who may answer a tool confirmation of a run besides the user it acts for, see
     * [io.whozoss.agentos.confirmation.ConfirmationAuthority].
     *
     * **`null` means "inherit the platform default"** (`agentos.case.confirmation-delegation-default`, DISALLOW unless
     * configured), see [effectiveConfirmationDelegation]. It is read when a confirmation is answered,
     * so a change applies to the confirmations already pending.
     */
    val confirmationDelegation: ConfirmationDelegation? = null,
) : Entity {
    /**
     * The confirmation delegation in force for this namespace: its own setting, else the platform default mode
     * (`agentos.case.confirmation-delegation-default`) with no tool restriction.
     */
    fun effectiveConfirmationDelegation(platformDefault: ConfirmationDelegationMode): ConfirmationDelegation =
        confirmationDelegation ?: ConfirmationDelegation(platformDefault)
}
