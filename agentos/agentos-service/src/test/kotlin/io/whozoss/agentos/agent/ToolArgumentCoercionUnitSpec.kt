package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs

class ToolArgumentCoercionUnitSpec :
    StringSpec({
        fun coercion(properties: String) =
            ToolArgumentCoercion("test__tool", """{"type":"object","properties":$properties}""")

        val edits = """{"edits":{"type":"array","items":{"type":"object"}}}"""

        "an array sent as JSON text is parsed" {
            coercion(edits).coerce("""{"edits":"[{\"path\":\"a.txt\"}]"}""") shouldBe """{"edits":[{"path":"a.txt"}]}"""
        }

        "an object sent as JSON text is parsed" {
            coercion("""{"options":{"type":"object"}}""").coerce("""{"options":"{\"depth\":2}"}""") shouldBe
                """{"options":{"depth":2}}"""
        }

        "a nullable array, typed with a list, is parsed" {
            coercion("""{"edits":{"type":["array","null"]}}""").coerce("""{"edits":"[1,2]"}""") shouldBe """{"edits":[1,2]}"""
        }

        "the other arguments are kept" {
            coercion("""{"edits":{"type":"array"},"dryRun":{"type":"boolean"}}""")
                .coerce("""{"dryRun":true,"edits":"[]"}""") shouldBe """{"dryRun":true,"edits":[]}"""
        }

        "the numbers of the other arguments keep their exact value" {
            coercion("""{"edits":{"type":"array"},"amount":{"type":"number"},"count":{"type":"integer"}}""")
                .coerce("""{"amount":12345678901234567.25,"count":123456789012345678901234567890,"edits":"[1.10]"}""") shouldBe
                """{"amount":12345678901234567.25,"count":123456789012345678901234567890,"edits":[1.10]}"""
        }

        "an input with nothing to repair is returned as given" {
            val input = """{ "edits" : [ {"path":"a.txt"} ] }"""
            coercion(edits).coerce(input) shouldBeSameInstanceAs input
        }

        "a string property holding JSON text, the content of a .json file, is left as sent" {
            val input = """{"content":"[{\"a\":1}]"}"""
            coercion("""{"content":{"type":"string"}}""").coerce(input) shouldBeSameInstanceAs input
        }

        "a property that also accepts a string is left as sent" {
            val input = """{"value":"[1]"}"""
            coercion("""{"value":{"type":["array","string"]}}""").coerce(input) shouldBeSameInstanceAs input
        }

        "a property declared with a composition or a reference is left as sent" {
            listOf(
                """{"value":{"type":"array","oneOf":[{"type":"array"}]}}""",
                """{"value":{"type":"array","anyOf":[{"type":"array"}]}}""",
                """{"value":{"type":"array","allOf":[{"type":"array"}]}}""",
                """{"value":{"type":"array","${'$'}ref":"#/defs/list"}}""",
                """{"value":{"description":"no type"}}""",
            ).forEach { properties ->
                val input = """{"value":"[1]"}"""
                coercion(properties).coerce(input) shouldBeSameInstanceAs input
            }
        }

        "text that is not JSON, or JSON of another type, is left as sent" {
            listOf(
                """{"edits":"not json"}""",
                """{"edits":"[1] and more"}""",
                """{"edits":"{\"path\":\"a.txt\"}"}""",
                """{"edits":"null"}""",
                """{"edits":""}""",
            ).forEach { input ->
                coercion(edits).coerce(input) shouldBeSameInstanceAs input
            }
        }

        "a nested property is left as sent" {
            val schema =
                """{"edits":{"type":"array","items":{"type":"object","properties":{"replacements":{"type":"array"}}}}}"""
            val input = """{"edits":[{"replacements":"[]"}]}"""
            coercion(schema).coerce(input) shouldBeSameInstanceAs input
        }

        "an input that is not a JSON object is returned as given" {
            listOf("", "not json", "[1]", "null").forEach { input ->
                coercion(edits).coerce(input) shouldBeSameInstanceAs input
            }
        }

        "a schema that cannot be read repairs nothing" {
            val input = """{"edits":"[]"}"""
            ToolArgumentCoercion("test__tool", "not a schema").coerce(input) shouldBeSameInstanceAs input
            ToolArgumentCoercion("test__tool", "").coerce(input) shouldBeSameInstanceAs input
        }
    })
