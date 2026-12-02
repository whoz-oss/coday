package io.whozoss.agentos.config

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.KotlinModule
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

/**
 * Unit tests for [yamlExportObjectMapper]: readable output and exact round-trip.
 */
class ReadableYamlUnitSpec :
    StringSpec({

        val writer = yamlExportObjectMapper()

        // Same reader as the filesystem importers.
        val reader = ObjectMapper(YAMLFactory()).registerModule(KotlinModule.Builder().build())

        fun write(value: Any?): String = writer.writeValueAsString(value)

        fun readMap(yaml: String): Map<String, Any?> =
            reader.readValue(yaml, object : TypeReference<Map<String, Any?>>() {})

        val roundTripStrings =
            listOf(
                "",
                " ",
                "  lead",
                "trail  ",
                "\ttab",
                "tab\t",
                "a\tb",
                "true",
                "yes",
                "No",
                "on",
                "null",
                "~",
                "123",
                "-7",
                "1.5",
                "0x1F",
                "0o17",
                "1_000",
                "1e3",
                ".inf",
                ".NaN",
                "2024-01-01",
                "<<",
                "- item",
                "key: value",
                "# hash",
                "a #b",
                "{{ARGUMENTS}}",
                "[x]",
                "'q'",
                "\"dq\"",
                "back\\slash",
                "*star",
                "&amp",
                "!bang",
                "|",
                ">",
                "%pct",
                "@at",
                "`tick",
                "https://example.com/a?b=c",
                "é ✓ 日本",
                "multi\nline",
                "multi\nline\n",
                "multi\nline\n\n",
                "\nleading break",
                "  indented\nsecond",
                "trailing space \nnext",
                "code:\n\tindented with tab\n",
                "crlf\r\nline",
                "cr\ronly",
                "sep\u2028x",
                "x".repeat(200),
            )

        // -------------------------------------------------------------------------
        // Round-trip
        // -------------------------------------------------------------------------

        "every string survives a round-trip as a map value" {
            roundTripStrings.forEach { s ->
                val yaml = write(mapOf("v" to s))
                val back = readMap(yaml)["v"]
                withClue("input=<$s> yaml=<$yaml>") { back shouldBe s }
            }
        }

        "every string survives a round-trip as a list item" {
            roundTripStrings.forEach { s ->
                val yaml = write(mapOf("l" to listOf(s)))
                val back = readMap(yaml)["l"]
                withClue("input=<$s> yaml=<$yaml>") { back shouldBe listOf(s) }
            }
        }

        // -------------------------------------------------------------------------
        // Styles
        // -------------------------------------------------------------------------

        "safe strings are written without quotes" {
            val yaml =
                write(
                    linkedMapOf(
                        "name" to "ExampleAgent",
                        "skill" to "agent-brief",
                        "tool" to "gradle",
                        "path" to "./agents/documentation/skill-index/ExampleAgent/index.md",
                        "model" to "claude-sonnet-4-5",
                    ),
                )

            yaml shouldBe
                """
                name: ExampleAgent
                skill: agent-brief
                tool: gradle
                path: ./agents/documentation/skill-index/ExampleAgent/index.md
                model: claude-sonnet-4-5

                """.trimIndent()
        }

        "strings that would read back as another type are quoted" {
            write(mapOf("v" to "true")) shouldBe "v: \"true\"\n"
            write(mapOf("v" to "123")) shouldBe "v: \"123\"\n"
            write(mapOf("v" to "0x1F")) shouldBe "v: \"0x1F\"\n"
            write(mapOf("v" to "")) shouldBe "v: \"\"\n"
        }

        "multiline strings are written as literal block scalars with the matching chomping indicator" {
            write(mapOf("v" to "a\nb")) shouldBe "v: |-\n  a\n  b\n"
            write(mapOf("v" to "a\nb\n")) shouldBe "v: |\n  a\n  b\n"
            write(mapOf("v" to "a\nb\n\n")) shouldBe "v: |+\n  a\n  b\n\n"
        }

        "strings with a CR line break stay double-quoted" {
            write(mapOf("v" to "crlf\r\nline")) shouldBe "v: \"crlf\\r\\nline\"\n"
        }

        "long strings stay on one line" {
            val long = "word ".repeat(60).trim()
            write(mapOf("v" to long)) shouldBe "v: $long\n"
        }

        "list items are indented under their key" {
            write(mapOf("l" to listOf("a", "b"))) shouldBe "l:\n  - a\n  - b\n"
        }

        // -------------------------------------------------------------------------
        // Null, empty list, absent
        // -------------------------------------------------------------------------

        "null is a bare key, distinct from an empty list" {
            val yaml = write(mapOf("m" to linkedMapOf("A" to null, "B" to emptyList<String>())))

            yaml.lines().filter { it.isNotEmpty() } shouldBe listOf("m:", "  A:", "  B: []")
            yaml shouldNotContain "null"

            @Suppress("UNCHECKED_CAST")
            val m = readMap(yaml)["m"] as Map<String, Any?>
            m.containsKey("A") shouldBe true
            m["A"] shouldBe null
            m.containsKey("B") shouldBe true
            m["B"] shouldBe emptyList<Any>()
            m.containsKey("C") shouldBe false
        }

        // -------------------------------------------------------------------------
        // Keys
        // -------------------------------------------------------------------------

        "number-like and boolean-like keys are quoted and read back as the same string key" {
            val yaml = write(linkedMapOf("123" to "a", "true" to "b", "plain" to "c"))

            yaml shouldContain "\"123\": a"
            yaml shouldContain "\"true\": b"
            yaml shouldContain "plain: c"
            readMap(yaml).keys.toList() shouldBe listOf("123", "true", "plain")
        }

        // -------------------------------------------------------------------------
        // copy()
        // -------------------------------------------------------------------------

        "copy of the mapper keeps the readable behaviour" {
            val copy = yamlExportObjectMapper().copy()

            copy.writeValueAsString(mapOf("m" to mapOf("A" to null))) shouldBe "m:\n  A:\n"
            copy.writeValueAsString(mapOf("v" to "a\nb")) shouldContain "|-"
            copy.writeValueAsString(mapOf("v" to "1")) shouldBe "v: \"1\"\n"
        }
    })
