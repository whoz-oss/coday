package io.whozoss.agentos.sdk.credential

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

class CredentialEnvironmentUnitSpec :
    StringSpec({
        timeout = 5000

        fun credential(
            type: CredentialType,
            vararg data: Pair<String, String>,
        ) = Credential(
            userId = UUID.randomUUID(),
            authSettingId = UUID.randomUUID(),
            credentialType = type,
            data = mapOf(*data),
        )

        // --- mapping ---

        "API_KEY maps the key to the variable named after the setting" {
            val mapping = CredentialEnvironment.variablesOf("MY_KEY", credential(CredentialType.API_KEY, "key" to "k-1"))

            mapping shouldBe CredentialEnvironment.Mapping.Variables(mapOf("MY_KEY" to "k-1"), secretName = "MY_KEY")
        }

        "BEARER_TOKEN maps the token to the variable named after the setting" {
            val mapping = CredentialEnvironment.variablesOf("MY_TOKEN", credential(CredentialType.BEARER_TOKEN, "token" to "t-1"))

            mapping shouldBe CredentialEnvironment.Mapping.Variables(mapOf("MY_TOKEN" to "t-1"), secretName = "MY_TOKEN")
        }

        "OAUTH_TOKENS maps the access token to the variable named after the setting" {
            val mapping =
                CredentialEnvironment.variablesOf(
                    "MY_OAUTH",
                    credential(CredentialType.OAUTH_TOKENS, "accessToken" to "a-1", "refreshToken" to "r-1"),
                )

            mapping shouldBe CredentialEnvironment.Mapping.Variables(mapOf("MY_OAUTH" to "a-1"), secretName = "MY_OAUTH")
        }

        "BASIC_AUTH maps the password to the name and the username to the _USERNAME variable" {
            val mapping =
                CredentialEnvironment.variablesOf(
                    "FORGE",
                    credential(CredentialType.BASIC_AUTH, "username" to "alice", "password" to "p-1"),
                )

            mapping shouldBe
                CredentialEnvironment.Mapping.Variables(
                    mapOf("FORGE" to "p-1", "FORGE_USERNAME" to "alice"),
                    secretName = "FORGE",
                )
        }

        "a null credential is unusable, with the no-credential reason" {
            CredentialEnvironment.variablesOf("MY_KEY", null) shouldBe
                CredentialEnvironment.Mapping.Unusable(CredentialEnvironment.noCredential("MY_KEY"))
            CredentialEnvironment.noCredential("MY_KEY") shouldBe
                "Auth Setting 'MY_KEY' gave no credential: its secret is empty, " +
                "or it is an OAuth setting whose authorization was not completed."
        }

        "blank or missing material is unusable, with the no-usable-secret reason" {
            CredentialEnvironment.variablesOf("MY_KEY", credential(CredentialType.API_KEY, "key" to "  ")) shouldBe
                CredentialEnvironment.Mapping.Unusable("Auth Setting 'MY_KEY' (API_KEY) carries no usable secret.")
            CredentialEnvironment.variablesOf("MY_KEY", credential(CredentialType.BEARER_TOKEN)) shouldBe
                CredentialEnvironment.Mapping.Unusable("Auth Setting 'MY_KEY' (BEARER_TOKEN) carries no usable secret.")
        }

        "BASIC_AUTH without a password or without a username is unusable" {
            CredentialEnvironment
                .variablesOf("FORGE", credential(CredentialType.BASIC_AUTH, "username" to "alice"))
                .shouldBeInstanceOf<CredentialEnvironment.Mapping.Unusable>()
            CredentialEnvironment
                .variablesOf("FORGE", credential(CredentialType.BASIC_AUTH, "password" to "p-1"))
                .shouldBeInstanceOf<CredentialEnvironment.Mapping.Unusable>()
        }

        // --- naming rule ---

        "usernameOf appends the suffix" {
            CredentialEnvironment.usernameOf("FORGE") shouldBe "FORGE_USERNAME"
        }

        "problemWith rejects a name that is not a valid variable name" {
            listOf("my-token", "1TOKEN", "Company Jira").forEach { name ->
                CredentialEnvironment.problemWith(name) shouldContain "not a valid environment variable name"
            }
        }

        "problemWith rejects reserved names and prefixes" {
            listOf("PATH", "BASH_ENV", "LD_PRELOAD", "DYLD_X", "BASH_FUNC_foo").forEach { name ->
                CredentialEnvironment.problemWith(name) shouldContain "reserved"
            }
        }

        "problemWith accepts names that only look like reserved ones" {
            listOf("path", "PATH_TOKEN", "LDAP_TOKEN", "GITHUB_TOKEN", "_x1").forEach { name ->
                CredentialEnvironment.problemWith(name) shouldBe null
            }
        }

        "problemWith explains a null or blank name" {
            listOf(null, "", "   ").forEach { name ->
                CredentialEnvironment.problemWith(name) shouldStartWith "No Auth Setting name was provided by the service"
            }
        }

        // --- redaction ---

        "Variables.toString prints the names and never a value" {
            val mapping =
                CredentialEnvironment.variablesOf(
                    "FORGE",
                    credential(CredentialType.BASIC_AUTH, "username" to "alice-user", "password" to "s3cr3t-pass"),
                )

            mapping.toString() shouldContain "FORGE"
            mapping.toString() shouldContain "FORGE_USERNAME"
            mapping.toString() shouldContain "values redacted"
            mapping.toString() shouldNotContain "s3cr3t-pass"
            mapping.toString() shouldNotContain "alice-user"
        }
    })
