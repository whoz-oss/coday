package io.whozoss.agentos.sdk.api.namespace

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegation
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import java.util.UUID

/**
 * HTTP DTO for Namespace entities — used as both request body and response body on
 * the `/api/namespaces` CRUD endpoints.
 *
 * @property id Server-assigned UUID. Null on create requests; always present in responses.
 * @property name Human-readable namespace name. Required on create.
 * @property description Optional description.
 * @property configPath Optional filesystem path to a directory containing base configuration
 *   for this namespace (agents, tools, etc.).
 * @property externalId Optional external identifier, e.g. a federation id from an external system.
 * @property defaultAgentName Logical name of the default agent for this namespace. Resolved at
 *   runtime against AgentConfig entries (case-insensitive). When null, messages without an
 *   @mention will produce an explicit error.
 * @property runCostThreshold Namespace-level default for the run cost threshold. Null means
 *   "inherit from the platform default", never "no limit" or "zero". When set, applies to
 *   all root cases in this namespace that do not declare their own threshold; a root case's
 *   threshold covers its sub-cases.
 * @property sharedExchangePath Optional absolute path on the server host that replaces the default
 *   directory of the namespace-shared file exchange (`<mountRoot>/<namespaceId>/shared`). Only a
 *   super-admin may set or change it; for anyone else an omitted value on update means "keep".
 * @property maxToolRounds Namespace-level override of the maximum number of tool rounds of one
 *   agent run. Null means "inherit from the platform default", never "no limit". On update, a
 *   null value clears an existing override, so clients editing another property must send the
 *   current value back.
 * @property adminCaseListing Namespace-level override of which cases the namespace administrators see in
 *   their case list. Null means "inherit from the platform default". It only drives the list, not who may
 *   read which case. The resolved value is on [NamespaceListItem.adminCaseListingEffective]. On update, a
 *   null value clears an existing override.
 */
@Schema(name = "Namespace")
@JsonIgnoreProperties(ignoreUnknown = true)
data class NamespaceDto(
    val id: UUID? = null,
    @field:NotBlank(message = "name must not be blank")
    val name: String,
    val description: String? = null,
    @field:Schema(
        description = "Optional filesystem path to a directory containing base configuration for this namespace (agents, tools, etc.).",
    )
    val configPath: String? = null,
    @field:Schema(description = "Optional external identifier for this namespace, e.g. a federation id from an external system")
    val externalId: String? = null,
    @field:Schema(
        description =
            "Logical name of the default agent for this namespace. Resolved at runtime against AgentConfig entries (case-insensitive)." +
                " When null, messages without an @mention will produce an explicit error.",
    )
    val defaultAgentName: String? = null,
    @field:Schema(
        description =
            "Namespace-level default for the run cost threshold, in the platform currency unit. " +
                "Null means inherit from the platform default. Applies to all root cases in this namespace " +
                "that do not declare their own threshold; a root case's threshold covers its sub-cases.",
    )
    @field:Min(value = 0, message = "runCostThreshold must be zero or positive")
    val runCostThreshold: Double? = null,
    @field:Schema(
        description =
            "Optional absolute path of a directory on the server host that replaces the default directory of the " +
                "namespace-shared file exchange. Only super-admins may set or change it. Created on first use.",
    )
    val sharedExchangePath: String? = null,
    @field:Schema(
        description =
            "Maximum number of tool rounds of one agent run in this namespace. Null means inherit from the " +
                "platform default (agentos.limits.agent-max-iterations). On PUT, null clears an existing override.",
    )
    @field:Min(value = 1, message = "maxToolRounds must be at least 1")
    val maxToolRounds: Int? = null,
    @field:Schema(description = "Cases admins see. Null inherits the platform default.")
    val adminCaseListing: AdminCaseListing? = null,
    @field:Schema(
        description =
            "Who may approve or reject a tool confirmation of a run besides the user it acts for. Null inherits the " +
                "platform default (agentos.case.confirmation-delegation-default, DISALLOW). DISALLOW: only that user. " +
                "ALLOW: case administrators too, for the listed tools (empty: every tool, except a tool running with " +
                "the user's personal account, which must be named exactly). PER_CASE: each case decides, starting at " +
                "DISALLOW, and can only narrow the list. Read when the answer is given, so a change applies to pending " +
                "confirmations. On PUT, null clears an existing setting.",
    )
    val confirmationDelegation: ConfirmationDelegation? = null,
)
