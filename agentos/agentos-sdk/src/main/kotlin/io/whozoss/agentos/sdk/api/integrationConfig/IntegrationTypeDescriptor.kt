package io.whozoss.agentos.sdk.api.integrationConfig

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import tools.jackson.databind.JsonNode
import io.swagger.v3.oas.annotations.media.Schema

/**
 * HTTP response item returned by `GET /api/integration-types` and
 * `GET /api/integration-types/{type}`.
 *
 * Describes a plugin integration type and its configuration schema. Clients can use
 * [configSchema] to render a dynamic configuration form for this integration type.
 *
 * @property type Machine-readable integration type identifier (e.g. `"GITHUB"`, `"JIRA"`).
 * @property displayName Human-readable name for display in the UI.
 * @property description Short description of what this integration provides.
 * @property configSchema JSON Schema describing the configuration object expected by
 *   [IntegrationConfigDto.parameters] for this type. Null when this integration requires
 *   no configuration.
 * @property builtIn True for built-in integrations enabled by adding their [type] directly to an
 *   agent's `integrations` map (no [IntegrationConfig] instance). False for regular,
 *   instance-backed integration types.
 * @property enabledByDefault What this instance grants an agent that has made no choice about this
 *   type — i.e. whose `integrations` map does not mention it at all. An agent's own choice always
 *   wins, in both directions; this only fills the gap. Clients render it so the "platform default"
 *   state of a toggle can say which way it resolves. Always false for non-[builtIn] types, which
 *   are never granted implicitly.
 * @property autoGrantable Whether a configuration of this type may set `autoGrant`, handing itself
 *   to every agent within its scope without the agent naming it. Carried here so a client can show
 *   the toggle only where the server would accept it, instead of duplicating the eligible-type list
 *   and drifting from it on the first addition. The server remains the authority: a configuration
 *   that sets the flag on a non-eligible type is rejected with HTTP 422.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class IntegrationTypeDescriptor(
    val type: String,
    val displayName: String,
    val description: String,
    val configSchema: JsonNode?,
    val builtIn: Boolean = false,
    @field:Schema(
        description =
            "What this instance grants an agent whose integrations map does not mention this type at all. " +
                "An agent's own choice always wins, in both directions; this only fills the gap, so a client can " +
                "label the \"platform default\" state of a toggle. Always false for non-built-in types.",
    )
    val enabledByDefault: Boolean = false,
    @field:Schema(
        description =
            "Whether a configuration of this type may set autoGrant, handing itself to every agent within its " +
                "scope without the agent naming it. Clients should show the toggle only when this is true; the " +
                "server rejects the flag on any other type with HTTP 422.",
    )
    val autoGrantable: Boolean = false,
    val environmentCapability: String? = null,
)
