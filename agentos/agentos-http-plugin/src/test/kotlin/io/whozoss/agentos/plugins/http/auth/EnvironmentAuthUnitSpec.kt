package io.whozoss.agentos.plugins.http.auth

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class EnvironmentAuthUnitSpec : StringSpec({
    "only short-lived environment grants refresh per operation" {
        var calls = 0
        val auth = RunAuth("ordinary") { calls++; AuthHeaderSpec.None }
        auth.spec()
        auth.spec()
        calls shouldBe 1
        val environment = RunAuth("personal") { calls++; AuthHeaderSpec.None }.forEachCall()
        environment.spec()
        environment.spec()
        calls shouldBe 3
    }
})
