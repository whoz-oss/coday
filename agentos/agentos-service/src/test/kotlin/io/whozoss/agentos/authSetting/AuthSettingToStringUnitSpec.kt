package io.whozoss.agentos.authSetting

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.util.UUID

/**
 * A secret must never reach a log through string interpolation: `toString()` of every auth setting
 * (domain and DTO) masks its secret fields, and keeps what identifies it.
 */
class AuthSettingToStringUnitSpec :
    StringSpec({
        timeout = 5000

        val secret = "s3cr3t-value-that-must-not-leak"

        "ApiKeyAuthSetting masks the api key" {
            val setting = ApiKeyAuthSetting(name = "my-api", apiKey = secret)

            setting.toString() shouldNotContain secret
            setting.toString() shouldContain "my-api"
            setting.toString() shouldContain "apiKey=***"
        }

        "BearerTokenAuthSetting masks the token" {
            val setting = BearerTokenAuthSetting(name = "my-bearer", token = secret)

            setting.toString() shouldNotContain secret
            setting.toString() shouldContain "my-bearer"
        }

        "BasicAuthAuthSetting masks the password and the username" {
            val setting = BasicAuthAuthSetting(name = "my-basic", username = "alice@example.com", password = secret)

            setting.toString() shouldNotContain secret
            setting.toString() shouldNotContain "alice@example.com"
            setting.toString() shouldContain "my-basic"
        }

        "every OAuth setting masks the client secret but keeps the client id" {
            val settings =
                listOf(
                    OAuthDiscoverableAuthSetting(name = "o1", clientId = "client-1", clientSecret = secret),
                    OAuthRegisteredAuthSetting(name = "o2", clientId = "client-1", clientSecret = secret),
                    OAuthCustomAuthSetting(name = "o3", clientId = "client-1", clientSecret = secret),
                    OAuthMcpDiscoverableAuthSetting(name = "o4", clientId = "client-1", clientSecret = secret),
                )

            settings.forEach {
                it.toString() shouldNotContain secret
                it.toString() shouldContain "client-1"
            }
        }

        "every auth setting DTO masks its secret" {
            val dtos =
                listOf<AuthSettingDto>(
                    ApiKeyAuthSettingDto(name = "d1", apiKey = secret),
                    BearerTokenAuthSettingDto(name = "d2", token = secret),
                    BasicAuthAuthSettingDto(name = "d3", username = "bob", password = secret),
                    OAuthDiscoverableAuthSettingDto(name = "d4", clientSecret = secret),
                    OAuthRegisteredAuthSettingDto(name = "d5", clientSecret = secret),
                    OAuthCustomAuthSettingDto(name = "d6", clientSecret = secret),
                    OAuthMcpDiscoverableAuthSettingDto(name = "d7", clientSecret = secret),
                )

            dtos.forEach {
                it.toString() shouldNotContain secret
                it.toString() shouldContain it.name
            }
        }

        "toString does not change equality nor the data map used for persistence" {
            val id = UUID.randomUUID()
            val a = ApiKeyAuthSetting(namespaceId = id, name = "x", apiKey = secret)
            val b = a.copy()

            (a == b) shouldBe true
            a.toDataMap() shouldBe mapOf("apiKey" to secret)
        }
    })
