package io.whozoss.agentos.plugins.environment

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import tools.jackson.databind.node.JsonNodeFactory

class EnvironmentProviderSpec : StringSpec({
    "only a catalogue identifier can cross the extension boundary" {
        val provider = EnvironmentProvider()
        val params = JsonNodeFactory.instance.objectNode().put("profile", "personal-app")
        provider.resolveProfile(params) shouldBe "personal-app"
        shouldThrow<IllegalArgumentException> { provider.resolveProfile(params.deepCopy().put("url", "https://example.org")) }
        shouldThrow<IllegalArgumentException> { provider.resolveProfile(params.put("profile", "../other")) }
    }
})
