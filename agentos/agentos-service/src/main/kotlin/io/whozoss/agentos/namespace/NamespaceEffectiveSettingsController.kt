package io.whozoss.agentos.namespace

import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.agent.EffectiveAgentSettings
import io.whozoss.agentos.agent.EffectiveAgentSettingsResolver
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.user.UserService
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The model and reasoning effort the caller's next message will run with, so the composer chip can show them.
 * Resolved for the caller by the same code as the agent launch ([EffectiveAgentSettingsResolver]).
 *
 * A light read, on purpose: it builds no tool, MCP client or OAuth flow, which is why the agent definition
 * endpoint is not used for it.
 */
@RestController
class NamespaceEffectiveSettingsController(
    private val effectiveAgentSettingsResolver: EffectiveAgentSettingsResolver,
    private val userService: UserService,
) {
    /**
     * @param agentName the agent addressed (typed after `@` or last selected), null for the namespace default agent
     * @param modelName the case model override, omitted when the case has none
     * @param reasoningEffort the case reasoning effort override, omitted when the case has none
     */
    @GetMapping("/api/namespaces/{namespaceId}/effective-settings", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    fun get(
        @PathVariable namespaceId: UUID,
        @RequestParam(required = false) agentName: String?,
        @RequestParam(required = false) modelName: String?,
        @RequestParam(required = false) reasoningEffort: ReasoningEffort?,
    ): NamespaceEffectiveSettingsResource =
        effectiveAgentSettingsResolver
            .resolve(namespaceId, userService.getCurrentUser().id, agentName, modelName, reasoningEffort)
            .toResource()
}

/**
 * The settings the next message runs with; every field is null when it does not resolve.
 *
 * @property agentName The agent that answers.
 * @property modelAlias The alias of the model, when it has one.
 * @property apiModelName The API name of the model; null when no model resolves.
 * @property reasoningEffort The level the provider receives; null when none is sent.
 * @property requestedReasoningEffort The level asked, the case's else the model's; null for the provider default.
 * @property effortApplies False when the provider takes no reasoning effort (Anthropic, Gemini).
 */
@Schema(
    name = "EffectiveSettings",
    description = "The settings the next message runs with; every field is null when it does not resolve.",
)
data class NamespaceEffectiveSettingsResource(
    @field:Schema(description = "The agent that answers.")
    val agentName: String? = null,
    @field:Schema(description = "The alias of the model, when it has one.")
    val modelAlias: String? = null,
    @field:Schema(description = "The API name of the model; null when no model resolves.")
    val apiModelName: String? = null,
    @field:Schema(description = "The level the provider receives; null when none is sent.")
    val reasoningEffort: ReasoningEffort? = null,
    @field:Schema(description = "The level asked, the case's else the model's; null for the provider default.")
    val requestedReasoningEffort: ReasoningEffort? = null,
    @field:Schema(description = "False when the provider takes no reasoning effort (Anthropic, Gemini).")
    val effortApplies: Boolean = true,
)

private fun EffectiveAgentSettings.toResource() =
    NamespaceEffectiveSettingsResource(
        agentName = agentName,
        modelAlias = modelAlias,
        apiModelName = apiModelName,
        reasoningEffort = reasoningEffort,
        requestedReasoningEffort = requestedReasoningEffort,
        effortApplies = effortApplies,
    )
