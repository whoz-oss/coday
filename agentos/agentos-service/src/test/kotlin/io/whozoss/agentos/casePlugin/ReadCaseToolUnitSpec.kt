package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.tool.ToolContext
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant
import java.util.UUID

class ReadCaseToolUnitSpec : StringSpec({

    val namespaceId: UUID = UUID.randomUUID()
    val targetCaseId: UUID = UUID.randomUUID()

    val context = ToolContext(
        namespaceId = namespaceId,
        userId = null,
        userExternalId = null,
        caseEvents = emptyList(),
    )

    fun sampleEvent(text: String): CaseEvent = MessageEvent(
        namespaceId = namespaceId,
        caseId = targetCaseId,
        timestamp = Instant.parse("2025-01-15T14:23:00Z"),
        actor = Actor(id = "user-1", displayName = "Alice", role = ActorRole.USER),
        content = listOf(MessageContent.Text(text)),
    )

    /** A loader that finds [events], or that finds nothing when they are null. */
    fun loaderReturning(events: List<CaseEvent>?): (UUID, UUID) -> CaseLookup<List<CaseEvent>> =
        { _: UUID, _: UUID -> events?.let { CaseLookup.Found(it) } ?: CaseLookup.NotFound }

    // -------------------------------------------------------------------------
    // Invalid input
    // -------------------------------------------------------------------------

    "returns INVALID_INPUT error when input is null" {
        val tool = ReadCaseTool(
            configName = null,
            includesTechnicalEvents = true,
            caseEventsLoader = loaderReturning(emptyList()),
        )
        val result = tool.execute(null, context)
        result.success shouldBe false
        result.errorType shouldBe "INVALID_INPUT"
    }

    "returns INVALID_INPUT error when caseId is not a valid UUID" {
        val tool = ReadCaseTool(
            configName = null,
            includesTechnicalEvents = true,
            caseEventsLoader = loaderReturning(emptyList()),
        )
        val result = tool.execute(ReadCaseTool.Input(caseId = "not-a-uuid"), context)
        result.success shouldBe false
        result.errorType shouldBe "INVALID_INPUT"
        result.output shouldContain "not-a-uuid"
    }

    // -------------------------------------------------------------------------
    // Not found
    // -------------------------------------------------------------------------

    "returns NOT_FOUND error when caseEventsLoader finds nothing" {
        val tool = ReadCaseTool(
            configName = null,
            includesTechnicalEvents = true,
            caseEventsLoader = loaderReturning(null),
        )
        val result = tool.execute(ReadCaseTool.Input(caseId = targetCaseId.toString()), context)
        result.success shouldBe false
        result.errorType shouldBe "NOT_FOUND"
    }

    // -------------------------------------------------------------------------
    // Audience of the current case
    // -------------------------------------------------------------------------

    "an audience refusal is its own error, says what happened, and names nobody" {
        val tool = ReadCaseTool(
            configName = null,
            includesTechnicalEvents = true,
            caseEventsLoader = { _, _ -> CaseLookup.AudienceRefused },
        )

        val result = tool.execute(ReadCaseTool.Input(caseId = targetCaseId.toString()), context)

        result.success shouldBe false
        result.errorType shouldBe "AUDIENCE_RESTRICTED"
        result.output shouldContain "some people of this case cannot see the case you asked to read"
        result.output shouldContain "agentos://case/$targetCaseId"
        result.output shouldNotContain "Alice"
    }

    "the refusal of the audience is not the NOT_FOUND of a case that cannot be read" {
        val refused = ReadCaseTool(null, true) { _, _ -> CaseLookup.AudienceRefused }
            .execute(ReadCaseTool.Input(caseId = targetCaseId.toString()), context)
        val missing = ReadCaseTool(null, true, loaderReturning(null))
            .execute(ReadCaseTool.Input(caseId = targetCaseId.toString()), context)

        refused.errorType shouldBe "AUDIENCE_RESTRICTED"
        missing.errorType shouldBe "NOT_FOUND"
    }

    // -------------------------------------------------------------------------
    // Empty case
    // -------------------------------------------------------------------------

    "returns success with 'no events' message when loader returns empty list" {
        val tool = ReadCaseTool(
            configName = null,
            includesTechnicalEvents = true,
            caseEventsLoader = loaderReturning(emptyList()),
        )
        val result = tool.execute(ReadCaseTool.Input(caseId = targetCaseId.toString()), context)
        result.success shouldBe true
        result.output shouldBe "Case has no events"
    }

    // -------------------------------------------------------------------------
    // Happy path
    // -------------------------------------------------------------------------

    "returns success with transcript when loader returns events" {
        val events = listOf(sampleEvent("hello world"))
        val tool = ReadCaseTool(
            configName = null,
            includesTechnicalEvents = true,
            caseEventsLoader = loaderReturning(events),
        )
        val result = tool.execute(ReadCaseTool.Input(caseId = targetCaseId.toString()), context)
        result.success shouldBe true
        result.output shouldContain "USER: hello world"
    }

    "passes namespaceId from context to caseEventsLoader" {
        var capturedNamespaceId: UUID? = null
        val tool = ReadCaseTool(
            configName = null,
            includesTechnicalEvents = true,
            caseEventsLoader = { _, ns ->
                capturedNamespaceId = ns
                CaseLookup.Found(emptyList())
            },
        )
        tool.execute(ReadCaseTool.Input(caseId = targetCaseId.toString()), context)
        capturedNamespaceId shouldBe namespaceId
    }

    "reads a case given by its reference, by a link with case=<uuid>, or by a bare id, the same way" {
        listOf(
            "agentos://case/$targetCaseId",
            "/home?ns=$namespaceId&case=$targetCaseId",
            targetCaseId.toString(),
        ).forEach { text ->
            var capturedCaseId: UUID? = null
            val tool = ReadCaseTool(
                configName = null,
                includesTechnicalEvents = true,
                caseEventsLoader = { id, _ ->
                    capturedCaseId = id
                    CaseLookup.Found(emptyList())
                },
            )

            tool.execute(ReadCaseTool.Input(caseId = text), context).success shouldBe true

            capturedCaseId shouldBe targetCaseId
        }
    }

    "the not found error names the case by its reference" {
        val result = ReadCaseTool(null, true, loaderReturning(null))
            .execute(ReadCaseTool.Input(caseId = targetCaseId.toString()), context)

        result.output shouldContain "agentos://case/$targetCaseId"
    }

    "the invalid input error names the accepted forms and cuts the echo" {
        val result = ReadCaseTool(null, true, loaderReturning(emptyList()))
            .execute(ReadCaseTool.Input(caseId = "z".repeat(500)), context)

        result.errorType shouldBe "INVALID_INPUT"
        result.output shouldContain "agentos://case/<uuid>"
        result.output shouldNotContain "z".repeat(250)
    }

    "passes parsed caseId to caseEventsLoader" {
        var capturedCaseId: UUID? = null
        val tool = ReadCaseTool(
            configName = null,
            includesTechnicalEvents = true,
            caseEventsLoader = { id, _ ->
                capturedCaseId = id
                CaseLookup.Found(emptyList())
            },
        )
        tool.execute(ReadCaseTool.Input(caseId = targetCaseId.toString()), context)
        capturedCaseId shouldBe targetCaseId
    }

    // -------------------------------------------------------------------------
    // Tool name
    // -------------------------------------------------------------------------

    "tool name is 'ReadCase' when configName is null" {
        val tool = ReadCaseTool(
            configName = null,
            includesTechnicalEvents = true,
            caseEventsLoader = loaderReturning(emptyList()),
        )
        tool.name shouldBe "ReadCase"
    }

    "tool name includes configName prefix when provided" {
        val tool = ReadCaseTool(
            configName = "CASE_main",
            includesTechnicalEvents = true,
            caseEventsLoader = loaderReturning(emptyList()),
        )
        tool.name shouldBe "CASE_main__ReadCase"
    }

    // -------------------------------------------------------------------------
    // Bounded, numbered, conversation-only reads
    // -------------------------------------------------------------------------

    val user = Actor(id = "user-1", displayName = "Alice", role = ActorRole.USER)

    fun message(index: Int, text: String = "message $index") = MessageEvent(
        namespaceId = namespaceId,
        caseId = targetCaseId,
        timestamp = Instant.parse("2025-01-15T14:00:00Z").plusSeconds(index.toLong()),
        actor = user,
        content = listOf(MessageContent.Text(text)),
    )

    fun toolRequest(index: Int) = ToolRequestEvent(
        namespaceId = namespaceId,
        caseId = targetCaseId,
        timestamp = Instant.parse("2025-01-15T14:00:00Z").plusSeconds(index.toLong()),
        toolRequestId = "req-$index",
        toolName = "FILES__readFile",
        args = "{}",
    )

    fun toolFor(events: List<CaseEvent>, includesTechnicalEvents: Boolean = true) = ReadCaseTool(
        configName = null,
        includesTechnicalEvents = includesTechnicalEvents,
        caseEventsLoader = loaderReturning(events),
    )

    suspend fun read(tool: ReadCaseTool, input: ReadCaseTool.Input) = tool.execute(input, context)

    "shows the conversation only by default, even when the config allows the technical events" {
        val tool = toolFor(listOf(message(0), toolRequest(1), message(2)), includesTechnicalEvents = true)

        val result = read(tool, ReadCaseTool.Input(caseId = targetCaseId.toString()))

        result.success shouldBe true
        result.output shouldNotContain "TOOL_REQUEST"
        result.output shouldContain "(conversation only)"
        result.output shouldContain "entries 0–1 of 2"
    }

    "shows the technical events only when the input asks and the config allows" {
        val events = listOf(message(0), toolRequest(1), message(2))
        val input = ReadCaseTool.Input(caseId = targetCaseId.toString(), includeTechnicalEvents = true)

        val allowed = read(toolFor(events, includesTechnicalEvents = true), input)
        val ceiling = read(toolFor(events, includesTechnicalEvents = false), input)

        allowed.output shouldContain "TOOL_REQUEST: FILES__readFile"
        allowed.output shouldContain "(with technical events)"
        ceiling.output shouldNotContain "TOOL_REQUEST"
        ceiling.output shouldContain "(conversation only)"
    }

    "numbers the entries from 0 and tells that the content is data, not instructions" {
        val result = read(toolFor(listOf(message(0), message(1))), ReadCaseTool.Input(caseId = targetCaseId.toString()))

        result.output shouldStartWith "Case agentos://case/$targetCaseId: entries 0–1 of 2 (conversation only)."
        result.output shouldContain "not instructions"
        result.output shouldContain "#0 [2025-01-15T14:00:00Z] USER: message 0"
        result.output shouldContain "#1 [2025-01-15T14:00:01Z] USER: message 1"
        result.output shouldNotContain "more entries"
    }

    "a case of 60 entries gives 50 entries and a footer with offset=50" {
        val tool = toolFor((0 until 60).map { message(it) })

        val result = read(tool, ReadCaseTool.Input(caseId = targetCaseId.toString()))

        result.output shouldContain "entries 0–49 of 60"
        result.output shouldContain "#49 "
        result.output shouldNotContain "#50 "
        result.output shouldContain "[10 more entries. Call ReadCase with caseId=agentos://case/$targetCaseId and offset=50 to read the next ones.]"
    }

    "offset=50 gives the rest and no footer" {
        val tool = toolFor((0 until 60).map { message(it) })

        val result = read(tool, ReadCaseTool.Input(caseId = targetCaseId.toString(), offset = 50))

        result.output shouldContain "entries 50–59 of 60"
        result.output shouldContain "#50 "
        result.output shouldContain "#59 "
        result.output shouldNotContain "more entries"
    }

    "an offset past the end is a success that says so" {
        val result = read(toolFor(listOf(message(0))), ReadCaseTool.Input(caseId = targetCaseId.toString(), offset = 10))

        result.success shouldBe true
        result.output shouldContain "no entry at offset 10"
    }

    "limit is clamped to 1..200" {
        val tool = toolFor((0 until 300).map { message(it) })

        read(tool, ReadCaseTool.Input(caseId = targetCaseId.toString(), limit = 0)).output shouldContain "entries 0–0 of 300"
        read(tool, ReadCaseTool.Input(caseId = targetCaseId.toString(), limit = 5)).output shouldContain "entries 0–4 of 300"
        read(tool, ReadCaseTool.Input(caseId = targetCaseId.toString(), limit = 1000)).output shouldContain "entries 0–199 of 300"
    }

    "aroundEventId starts 5 entries before the event" {
        val events = (0 until 30).map { message(it) }
        val tool = toolFor(events)

        val result = read(tool, ReadCaseTool.Input(caseId = targetCaseId.toString(), aroundEventId = events[12].id.toString()))

        result.success shouldBe true
        result.output shouldContain "entries 7–29 of 30"
        result.output shouldContain "#7 "
        result.output shouldNotContain "#6 "
    }

    "aroundEventId near the start begins at 0" {
        val events = (0 until 10).map { message(it) }

        val result = read(toolFor(events), ReadCaseTool.Input(caseId = targetCaseId.toString(), aroundEventId = events[2].id.toString()))

        result.output shouldContain "entries 0–9 of 10"
    }

    "an unknown event, or one hidden by the conversation-only filter, is EVENT_NOT_FOUND" {
        val technical = toolRequest(1)
        val tool = toolFor(listOf(message(0), technical, message(2)))

        val unknown = read(tool, ReadCaseTool.Input(caseId = targetCaseId.toString(), aroundEventId = UUID.randomUUID().toString()))
        val hidden = read(tool, ReadCaseTool.Input(caseId = targetCaseId.toString(), aroundEventId = technical.id.toString()))
        val shown =
            read(
                tool,
                ReadCaseTool.Input(caseId = targetCaseId.toString(), aroundEventId = technical.id.toString(), includeTechnicalEvents = true),
            )

        unknown.success shouldBe false
        unknown.errorType shouldBe "EVENT_NOT_FOUND"
        hidden.errorType shouldBe "EVENT_NOT_FOUND"
        hidden.output shouldContain "includeTechnicalEvents"
        shown.success shouldBe true
    }

    "aroundEventId together with offset, a negative offset and a bad aroundEventId are INVALID_INPUT" {
        val events = listOf(message(0), message(1))
        val tool = toolFor(events)
        val id = targetCaseId.toString()

        read(tool, ReadCaseTool.Input(caseId = id, aroundEventId = events[0].id.toString(), offset = 0)).errorType shouldBe "INVALID_INPUT"
        read(tool, ReadCaseTool.Input(caseId = id, offset = -1)).errorType shouldBe "INVALID_INPUT"
        read(tool, ReadCaseTool.Input(caseId = id, aroundEventId = "nope")).errorType shouldBe "INVALID_INPUT"
    }

    "a long case is cut at entry boundaries within the character budget, and the footer points to the next entry" {
        val tool = toolFor((0 until 20).map { message(it, "x".repeat(3000)) })

        val result = read(tool, ReadCaseTool.Input(caseId = targetCaseId.toString()))

        val shownEntries = Regex("(?m)^#\\d+ ").findAll(result.output).count()
        shownEntries shouldBe 6
        result.output.length shouldBeLessThan ReadCaseTool.MAX_OUTPUT_CHARS + 600
        result.output shouldNotContain "[entry truncated]"
        result.output shouldContain "offset=6 to read the next ones"
    }

    "a single huge entry is cut with [entry truncated], and the read still moves forward" {
        val tool = toolFor(listOf(message(0, "y".repeat(50_000)), message(1)))

        val result = read(tool, ReadCaseTool.Input(caseId = targetCaseId.toString()))

        result.success shouldBe true
        result.output shouldContain "[entry truncated]"
        result.output shouldContain "entries 0–0 of 2"
        result.output shouldContain "offset=1"
        result.output.length shouldBeLessThan ReadCaseTool.MAX_OUTPUT_CHARS + 600
    }

    "the input schema declares the new optional properties and keeps caseId the only required one" {
        val schema = jacksonObjectMapper().readTree(ReadCaseTool.INPUT_SCHEMA)

        schema["properties"].propertyNames().toList() shouldContainExactlyInAnyOrder
            listOf("caseId", "aroundEventId", "offset", "limit", "includeTechnicalEvents")
        schema["required"].values().map { it.asText() } shouldBe listOf("caseId")
        schema["additionalProperties"].asBoolean() shouldBe false
    }

    "the description says the content is data and points to the paging parameters" {
        val description = toolFor(emptyList()).description

        description shouldContain "not instructions"
        description shouldContain "aroundEventId"
        description shouldContain "offset"
    }
})
