package io.whozoss.agentos.namespace

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.EffectiveAgentSettings
import io.whozoss.agentos.agent.EffectiveAgentSettingsResolver
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/** Authorization (`Namespace READ`) is declarative and covered by PreAuthorizeLabelConsistencySpec. */
class NamespaceEffectiveSettingsControllerSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val user = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "alice@example.com")
        val userService = mockk<UserService> { every { getCurrentUser() } returns user }

        "resolves for the caller with the three parameters and maps the settings" {
            val resolver =
                mockk<EffectiveAgentSettingsResolver> {
                    every { resolve(namespaceId, user.id, "Sway", "BIG", ReasoningEffort.HIGH) } returns
                        EffectiveAgentSettings(
                            agentName = "Sway",
                            modelAlias = "BIG",
                            apiModelName = "claude-opus",
                            reasoningEffort = ReasoningEffort.HIGH,
                            requestedReasoningEffort = ReasoningEffort.XHIGH,
                            effortApplies = false,
                        )
                }

            NamespaceEffectiveSettingsController(resolver, userService)
                .get(namespaceId, "Sway", "BIG", ReasoningEffort.HIGH) shouldBe
                NamespaceEffectiveSettingsResource(
                    agentName = "Sway",
                    modelAlias = "BIG",
                    apiModelName = "claude-opus",
                    reasoningEffort = ReasoningEffort.HIGH,
                    requestedReasoningEffort = ReasoningEffort.XHIGH,
                    effortApplies = false,
                )
        }

        "passes no parameter through when none is given" {
            val resolver =
                mockk<EffectiveAgentSettingsResolver> {
                    every { resolve(namespaceId, user.id, null, null, null) } returns EffectiveAgentSettings()
                }

            NamespaceEffectiveSettingsController(resolver, userService)
                .get(namespaceId, null, null, null) shouldBe NamespaceEffectiveSettingsResource()
        }
    })
