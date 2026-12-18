package io.whozoss.agentos.scheduledPrompt

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.api.scheduledPrompt.ScheduledPromptTestRunRequest
import jakarta.validation.Validation
import java.util.UUID

/** Bean Validation of the body of the test run endpoint. */
class ScheduledPromptTestRunRequestValidationSpec :
    StringSpec({
        val validator = Validation.buildDefaultValidatorFactory().validator
        val mapper = ObjectMapper()
        val validFlow = mapper.readTree("""{"search": {"tool": "SearchItems"}, "act": {"agentName": "Reporter"}}""")

        fun request(
            namespaceId: UUID? = UUID.randomUUID(),
            namespaceExternalId: String? = null,
            promptContent: String = "Review this item.",
            flowConfiguration: com.fasterxml.jackson.databind.JsonNode = validFlow,
            name: String? = null,
            maxCases: Int? = null,
        ) = ScheduledPromptTestRunRequest(
            namespaceId = namespaceId,
            namespaceExternalId = namespaceExternalId,
            agentConfigId = UUID.randomUUID(),
            promptContent = promptContent,
            flowConfiguration = flowConfiguration,
            name = name,
            maxCases = maxCases,
        )

        fun messages(request: ScheduledPromptTestRunRequest) = validator.validate(request).map { it.message }

        "a complete request is valid, with the namespace by id or by external id" {
            messages(request()).shouldBeEmpty()
            messages(request(namespaceId = null, namespaceExternalId = "ns-a")).shouldBeEmpty()
        }

        "exactly one namespace identifier is required" {
            messages(request(namespaceId = null)) shouldBe listOf("Provide exactly one of namespaceId or namespaceExternalId")
            messages(request(namespaceExternalId = "ns-a")) shouldBe listOf("Provide exactly one of namespaceId or namespaceExternalId")
        }

        "a blank prompt content is refused" {
            messages(request(promptContent = "  ")) shouldHaveSize 1
        }

        "an oversized prompt content or name is refused" {
            messages(request(promptContent = "x".repeat(ScheduledPromptTestRunRequest.MAX_PROMPT_LENGTH + 1))) shouldHaveSize 1
            messages(request(name = "x".repeat(ScheduledPromptTestRunRequest.MAX_NAME_LENGTH + 1))) shouldHaveSize 1
        }

        "a flow configuration that is not a JSON object is refused" {
            val expected = "flowConfiguration must be a JSON object of at most ${ScheduledPromptTestRunRequest.MAX_FLOW_CONFIGURATION_LENGTH} characters"
            messages(request(flowConfiguration = mapper.readTree("[1, 2]"))) shouldBe listOf(expected)
            messages(request(flowConfiguration = mapper.readTree("\"text\""))) shouldBe listOf(expected)
            messages(request(flowConfiguration = com.fasterxml.jackson.databind.node.NullNode.instance)) shouldBe listOf(expected)
        }

        "an oversized flow configuration is refused" {
            val big = mapper.createObjectNode().put("x", "y".repeat(ScheduledPromptTestRunRequest.MAX_FLOW_CONFIGURATION_LENGTH))
            messages(request(flowConfiguration = big)) shouldHaveSize 1
        }

        "maxCases is optional, and the default and the limit are the named constants" {
            ScheduledPromptTestRunRequest.DEFAULT_MAX_CASES shouldBe 5
            ScheduledPromptTestRunRequest.MAX_CASES_LIMIT shouldBe 10
            messages(request(maxCases = null)).shouldBeEmpty()
        }

        "maxCases from 1 to the limit is accepted" {
            messages(request(maxCases = 1)).shouldBeEmpty()
            messages(request(maxCases = ScheduledPromptTestRunRequest.MAX_CASES_LIMIT)).shouldBeEmpty()
        }

        "maxCases below 1 or above the limit is refused" {
            messages(request(maxCases = 0)) shouldBe listOf("maxCases must be at least 1")
            messages(request(maxCases = -1)) shouldBe listOf("maxCases must be at least 1")
            messages(request(maxCases = ScheduledPromptTestRunRequest.MAX_CASES_LIMIT + 1)) shouldBe
                listOf("maxCases must be at most ${ScheduledPromptTestRunRequest.MAX_CASES_LIMIT}")
        }
    })
