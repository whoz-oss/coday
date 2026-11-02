package io.whozoss.agentos.app

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

/** How the calling app is recognised: by key, or by name alone when keys are not required (trials). */
class AppPropertiesSpec :
    StringSpec({
        val registrations =
            listOf(
                AppProperties.Registration(name = "factory", key = "factory-secret"),
                AppProperties.Registration(name = "coday-durable", key = ""),
            )

        "with keys required, only a matching key is recognised" {
            val props = AppProperties(registrations, requireKey = true)
            props.resolve("factory-secret", null)?.name shouldBe "factory"
            props.resolve(null, "factory") shouldBe null
            props.resolve("guess", "coday-durable") shouldBe null
        }

        "with keys not required, the name alone is enough, even for a blank-key registration" {
            val props = AppProperties(registrations, requireKey = false)
            props.resolve(null, "coday-durable")?.name shouldBe "coday-durable"
            props.resolve(null, "factory")?.name shouldBe "factory"
            props.resolve("factory-secret", "coday-durable")?.name shouldBe "factory"
            props.resolve(null, "unknown") shouldBe null
            props.resolve(null, null) shouldBe null
        }
    
        "grants: exact names and INTEGRATION__* wildcards; integrations in grant order" {
            val app =
                AppProperties.Registration(
                    name = "coday-durable",
                    tools = listOf("ATLASSIAN__createJiraIssue", "DATADOG__*", "ATLASSIAN__searchJiraIssuesUsingJql"),
                )
            app.grants("ATLASSIAN__createJiraIssue") shouldBe true
            app.grants("ATLASSIAN__deleteJiraIssue") shouldBe false
            app.grants("DATADOG__search_datadog_logs") shouldBe true
            app.grants("DATADOGX__search") shouldBe false
            app.integrations shouldBe listOf("ATLASSIAN", "DATADOG")
        }
    })
