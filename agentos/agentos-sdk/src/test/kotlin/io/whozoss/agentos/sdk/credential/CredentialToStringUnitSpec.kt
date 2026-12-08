package io.whozoss.agentos.sdk.credential

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.util.UUID

class CredentialToStringUnitSpec :
    StringSpec({
        timeout = 5000

        "toString prints the keys of the data and never its values" {
            val credential =
                Credential(
                    userId = UUID.randomUUID(),
                    authSettingId = UUID.randomUUID(),
                    credentialType = CredentialType.OAUTH_TOKENS,
                    data = mapOf("accessToken" to "access-that-must-not-leak", "refreshToken" to "refresh-that-must-not-leak"),
                )

            credential.toString() shouldNotContain "access-that-must-not-leak"
            credential.toString() shouldNotContain "refresh-that-must-not-leak"
            credential.toString() shouldContain "accessToken"
            credential.toString() shouldContain "refreshToken"
        }

        "toString does not change equality" {
            val credential =
                Credential(
                    userId = UUID.randomUUID(),
                    authSettingId = UUID.randomUUID(),
                    credentialType = CredentialType.API_KEY,
                    data = mapOf("key" to "k"),
                )

            (credential == credential.copy()) shouldBe true
        }
    })
