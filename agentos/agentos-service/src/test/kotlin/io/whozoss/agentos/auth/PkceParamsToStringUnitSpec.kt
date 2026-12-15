package io.whozoss.agentos.auth

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class PkceParamsToStringUnitSpec :
    StringSpec({
        timeout = 5000

        "PkceParams never prints the code verifier" {
            val pkce = PkceParams(codeVerifier = "verifier-that-must-not-leak", codeChallenge = "public-challenge")

            pkce.toString() shouldNotContain "verifier-that-must-not-leak"
            pkce.toString() shouldContain "public-challenge"
            pkce.codeVerifier shouldBe "verifier-that-must-not-leak"
        }
    })
