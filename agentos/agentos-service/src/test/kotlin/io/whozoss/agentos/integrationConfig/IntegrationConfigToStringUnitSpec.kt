package io.whozoss.agentos.integrationConfig

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

/** The parameters of an integration may hold credentials: `toString()` shows their keys only. */
class IntegrationConfigToStringUnitSpec :
    StringSpec({
        timeout = 5000

        val secret = "tok-3n-that-must-not-leak"
        val parameters = ObjectMapper().readTree("""{"baseUrl": "https://api.example.com", "token": "$secret"}""")

        "IntegrationConfig prints the keys of its parameters but never their values" {
            val config = IntegrationConfig(name = "MY_API", integrationType = "HTTP_API", parameters = parameters)

            config.toString() shouldNotContain secret
            config.toString() shouldNotContain "api.example.com"
            config.toString() shouldContain "MY_API"
            config.toString() shouldContain "token"
        }

        "toString does not change equality" {
            val config = IntegrationConfig(name = "MY_API", integrationType = "HTTP_API", parameters = parameters)

            (config == config.copy()) shouldBe true
            config.parameters!!["token"].asText() shouldBe secret
        }
    })
