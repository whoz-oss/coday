package io.whozoss.agentos.integrationConfig

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import io.whozoss.agentos.sdk.api.integrationConfig.IntegrationConfigSource
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.entity.ScopedEntity
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * Persistent integration configuration.
 *
 * Scoped to a namespace, a user, or both — at least one of [namespaceId] / [userId]
 * must be non-null. This constraint is enforced by [IntegrationConfigServiceImpl.create]
 * (and re-checked on update for defence-in-depth).
 *
 * Triple-mode (namespaceId, userId):
 * - (X, null)  = namespace-only — shared by all members of namespace X (default Epic 4 behaviour)
 * - (null, Y)  = user-only — personal config of user Y, applies cross-namespace (user-global)
 * - (X, Y)     = both — personal config of user Y limited to namespace X (user × namespace)
 *
 * The [integrationType] determines which [io.whozoss.agentos.sdk.tool.ToolPlugin] will
 * be used to instantiate tools from this configuration. Multiple instances of the same
 * type can coexist within a scope (e.g. JIRA_PROD and JIRA_STAGING).
 *
 * Uniqueness constraint: (namespaceId, userId, name) must be unique — enforced by
 * [IntegrationConfigServiceImpl]. NULL values participate in the constraint, so
 * (ns=A, user=NULL, name="JIRA"), (ns=NULL, user=alice, name="JIRA") and
 * (ns=A, user=alice, name="JIRA") may coexist as three independent rows.
 *
 * TODO: [parameters] may contain sensitive credentials (API keys, tokens). Currently stored and
 *   returned in clear text. A future iteration should encrypt at-rest and mask in API responses.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
data class IntegrationConfig(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID? = null,
    override val userId: UUID? = null,
    val name: String,
    val integrationType: String,
    val description: String? = null,
    val parameters: JsonNode? = null,
    val authSettingName: String? = null,
    /** Runtime origin. Neo4j is the safe default for existing persisted records. */
    val source: IntegrationConfigSource = IntegrationConfigSource.NEO4J,
    /**
     * When `true`, this configuration is granted to every agent within its scope without the agent
     * having to name it in [io.whozoss.agentos.agentConfig.AgentConfig.integrations].
     *
     * The scope of the grant is exactly the scope of this config, so no new scope concept is
     * introduced — the four-tier overlay above already carries it:
     *
     * | Scope            | Reach of the grant                  |
     * |------------------|-------------------------------------|
     * | Platform         | every agent of the environment      |
     * | Namespace-shared | every agent of that namespace       |
     * | User-scoped      | the runs of that user               |
     *
     * An agent always keeps the last word: mapping this config's [name] to an **empty list** in its
     * `integrations` is a sovereign opt-out that beats `autoGrant`. That escape hatch is what
     * protects an autonomous, webhook-triggered agent — one nobody is listening to — from being
     * handed an interactive tool whose unanswered question would block the case indefinitely.
     *
     * Only the types listed in [IntegrationTypeConstraints.AUTO_GRANTABLE_TYPES] may set this flag;
     * [IntegrationConfigServiceImpl] rejects the others. Defaults to `false`, so an existing
     * deployment sees no change.
     */
    val autoGrant: Boolean = false,
    val environmentName: String? = null,
) : ScopedEntity {
    /** Never prints the content of [parameters] (may hold credentials), only its top-level keys. */
    override fun toString(): String =
        "IntegrationConfig(id=$id, namespaceId=$namespaceId, userId=$userId, name=$name, integrationType=$integrationType, " +
            "authSettingName=$authSettingName, source=$source, autoGrant=$autoGrant, " +
            "parameters=${parameters?.propertyNames()?.toList() ?: "null"})"
}
