package io.whozoss.agentos.sdk.api.integrationConfig

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import tools.jackson.databind.JsonNode
import java.util.UUID

/**
 * HTTP DTO for IntegrationConfig entities — used as both request body and response body
 * on the `/api/integration-configs` endpoints.
 *
 * At least one of [namespaceId] / [userId] must be non-null. This constraint is
 * enforced server-side; callers that supply neither will receive HTTP 400.
 *
 * Scope semantics (same as [io.whozoss.agentos.sdk.api.aiProvider.AiProviderDto]):
 * - `(namespaceId, null)` → namespace-shared config
 * - `(null, userId)`      → user-global config
 * - `(namespaceId, userId)` → user × namespace override
 *
 * [parameters] is an opaque JSON node containing integration-specific configuration
 * (API keys, tokens, URLs, etc.). The schema for [parameters] is defined per
 * [integrationType] and can be retrieved from `GET /api/integration-types/{type}`.
 *
 * Note: [parameters] may contain sensitive credentials. Callers should treat the
 * value as write-only and not store or log it unnecessarily.
 */
@Schema(name = "IntegrationConfig")
@JsonIgnoreProperties(ignoreUnknown = true)
data class IntegrationConfigDto(
    val id: UUID? = null,
    @field:Schema(
        description = "Configuration origin. FILESYSTEM entries are read-only; no local path is exposed.",
        accessMode = Schema.AccessMode.READ_ONLY,
    )
    val source: IntegrationConfigSource = IntegrationConfigSource.NEO4J,
    @field:Schema(types = ["string", "null"], format = "uuid")
    val namespaceId: UUID? = null,
    @field:Schema(types = ["string", "null"], format = "uuid")
    val userId: UUID? = null,
    @field:NotBlank
    val name: String,
    @field:NotBlank
    val integrationType: String,
    val description: String? = null,
    val parameters: JsonNode? = null,
    val authSettingName: String? = null,
    /**
     * When `true`, this configuration is granted to every agent within its scope without the agent
     * having to name it in its `integrations` map. The reach of the grant is the scope of the
     * config itself: platform = the whole environment, namespace-shared = every agent of that
     * namespace, user-scoped = that user's runs.
     *
     * An agent keeps the last word: mapping this config's [name] to an empty list in its
     * `integrations` opts out, and that opt-out beats `autoGrant`.
     *
     * Only a restricted set of integration types may set this flag; the others are rejected with
     * HTTP 422. Defaults to `false`.
     */
    val autoGrant: Boolean = false,
    val environmentName: String? = null,
) {
    /** Never prints the content of [parameters] (may hold credentials), only its top-level keys. */
    override fun toString(): String =
        "IntegrationConfigDto(id=$id, namespaceId=$namespaceId, userId=$userId, name=$name, integrationType=$integrationType, " +
            "authSettingName=$authSettingName, source=$source, autoGrant=$autoGrant, " +
            "parameters=${parameters?.propertyNames()?.toList() ?: "null"})"
}
