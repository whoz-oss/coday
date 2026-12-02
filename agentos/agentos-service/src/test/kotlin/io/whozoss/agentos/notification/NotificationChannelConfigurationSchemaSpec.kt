package io.whozoss.agentos.notification

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.notification.admin.NotificationChannelConfigurationSchema
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelDescriptor

class NotificationChannelConfigurationSchemaSpec :
    StringSpec({
        val mapper = ObjectMapper()
        val secretValue = "value-xyz"

        fun schema(json: String): JsonNode = mapper.readTree(json)

        fun descriptor(schema: JsonNode?) = NotificationChannelDescriptor(NotificationChannelId("c1"), "C", "d", schema)

        fun values(json: String): ObjectNode = mapper.readTree(json) as ObjectNode

        val supported =
            schema(
                """
                {"type":"object","required":["host","token"],"properties":{
                  "host":{"type":"string","title":"Host","minLength":2,"maxLength":10},
                  "port":{"type":"integer","minimum":1,"maximum":100,"default":25},
                  "mode":{"type":"string","enum":["smtp","ses"]},
                  "code":{"type":"string","pattern":"^[a-z]+$"},
                  "secure":{"type":"boolean"},
                  "token":{"type":"string","writeOnly":true}
                }}
                """,
            )

        "a flat schema of scalar properties with secrets is supported" {
            NotificationChannelConfigurationSchema.check(descriptor(supported))
            NotificationChannelConfigurationSchema.check(descriptor(null))
        }

        listOf(
            "a nested object" to """{"type":"object","properties":{"server":{"type":"object"}}}""",
            "an array" to """{"type":"object","properties":{"server":{"type":"array"}}}""",
            "a secret that is not a string" to
                """{"type":"object","properties":{"server":{"type":"integer","writeOnly":true}}}""",
            "a default on a secret" to
                """{"type":"object","properties":{"server":{"type":"string","writeOnly":true,"default":"x"}}}""",
            "an unsupported keyword" to
                """{"type":"object","properties":{"server":{"type":"string","oneOf":[]}}}""",
        ).forEach { (name, json) ->
            "$name fails the startup, naming the channel and the property" {
                val message = shouldThrow<IllegalStateException> { NotificationChannelConfigurationSchema.check(descriptor(schema(json))) }.message

                message shouldContain "c1"
                message shouldContain "server"
            }
        }

        "a valid configuration has no error" {
            NotificationChannelConfigurationSchema
                .validate(supported, values("""{"host":"smtp","port":25,"mode":"ses","code":"abc","secure":true,"token":"t"}"""))
                .shouldBeEmpty()
        }

        "each failure has its code, and no message contains the submitted value" {
            val cases =
                listOf(
                    """{"nope":"$secretValue"}""" to NotificationChannelConfigurationSchema.UNKNOWN_FIELD,
                    """{"port":"$secretValue"}""" to NotificationChannelConfigurationSchema.INVALID_TYPE,
                    """{"secure":"$secretValue"}""" to NotificationChannelConfigurationSchema.INVALID_TYPE,
                    """{"mode":"$secretValue"}""" to NotificationChannelConfigurationSchema.NOT_ALLOWED,
                    """{"host":"x"}""" to NotificationChannelConfigurationSchema.TOO_SHORT,
                    """{"host":"$secretValue-$secretValue"}""" to NotificationChannelConfigurationSchema.TOO_LONG,
                    """{"code":"$secretValue"}""" to NotificationChannelConfigurationSchema.PATTERN_MISMATCH,
                    """{"port":0}""" to NotificationChannelConfigurationSchema.TOO_SMALL,
                    """{"port":101}""" to NotificationChannelConfigurationSchema.TOO_LARGE,
                    """{"token":123}""" to NotificationChannelConfigurationSchema.INVALID_TYPE,
                )
            cases.forEach { (json, code) ->
                val errors = NotificationChannelConfigurationSchema.validate(supported, values(json))
                errors.map { it.code } shouldContainExactly listOf(code)
                errors.forEach {
                    it.message shouldNotContain secretValue
                    it.message shouldNotContain "101"
                }
            }
        }

        "an empty or null secret means keep and is not validated" {
            NotificationChannelConfigurationSchema.validate(supported, values("""{"token":""}""")).shouldBeEmpty()
            NotificationChannelConfigurationSchema.validate(supported, values("""{"token":null}""")).shouldBeEmpty()
        }

        "a missing required field is not a validation error but makes the configuration incomplete" {
            NotificationChannelConfigurationSchema.validate(supported, values("""{"port":25}""")).shouldBeEmpty()
            NotificationChannelConfigurationSchema.missingRequired(supported, values("""{"port":25}""")) shouldBe true
        }

        "a stored secret counts as present for the required fields" {
            NotificationChannelConfigurationSchema.missingRequired(supported, values("""{"host":"smtp","token":"t"}""")) shouldBe false
            NotificationChannelConfigurationSchema.missingRequired(supported, values("""{"host":"smtp","token":""}""")) shouldBe true
        }

        "the public values drop the secrets, and the states say whether they are stored" {
            val stored = values("""{"host":"smtp","token":"$secretValue"}""")

            NotificationChannelConfigurationSchema.publicValues(supported, stored).toString() shouldNotContain secretValue
            NotificationChannelConfigurationSchema.publicValues(supported, stored).has("host") shouldBe true
            NotificationChannelConfigurationSchema.secretStates(supported, stored).map { it.field to it.configured } shouldContainExactly
                listOf("token" to true)
            NotificationChannelConfigurationSchema.secretStates(supported, values("{}")).map { it.configured } shouldContainExactly listOf(false)
        }
    })
