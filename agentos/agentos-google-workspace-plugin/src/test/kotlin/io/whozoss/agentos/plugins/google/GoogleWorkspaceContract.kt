package io.whozoss.agentos.plugins.google

import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.plugins.google.mcp.McpTransport
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.credential.CredentialType
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import java.nio.file.Files
import java.util.UUID

// Test fixtures standing for the server connection policy: every service the plugin knows, with its scope.
private const val C_DRIVE = "https://www.googleapis.com/auth/drive.readonly"
private const val C_CALENDAR = "https://www.googleapis.com/auth/calendar.readonly"
private const val C_GMAIL = "https://www.googleapis.com/auth/gmail.readonly"
private const val C_COMPOSE = "https://www.googleapis.com/auth/gmail.compose"
private const val C_EVENTS = "https://www.googleapis.com/auth/calendar.events"
private const val C_FILE = "https://www.googleapis.com/auth/drive.file"

/** The protocols the plugin can speak to Google. A contract scenario runs against each of them. */
internal enum class Backend { REST, MCP }

/**
 * The behaviour the plugin promises to agents, independent of how it talks to Google.
 *
 * Every scenario is written against a [GoogleWorld] and the tools as an agent sees them (names, arguments, answers,
 * refusal codes), never against a URL, a query parameter or an MCP tool name. A concrete spec gives the backend: the
 * same scenarios then run against the REST emulator today and the MCP emulator tomorrow, which is what proves the
 * migration does not regress.
 *
 * Where the backends are known to differ, the scenario says so with [divergence]: the expected result is written for
 * each backend, nothing is skipped in silence.
 *
 * Protocol-level guarantees (routes, pagination cursors, body limits, JSON-RPC errors) stay in the specs of each
 * transport: they are not part of this contract.
 */
abstract class GoogleWorkspaceContract internal constructor(
    private val backend: Backend,
    private val transportFor: (GoogleWorld) -> GoogleTransport,
    /** The MCP servers of the backend, and their endpoints in the connection policy; none for a REST backend. */
    private val mcpFor: ((GoogleWorld) -> McpTransport)? = null,
    private val endpoints: Map<String, String> = emptyMap(),
) : StringSpec() {
    private val mapper = jacksonObjectMapper()
    private val namespace: UUID = UUID.randomUUID()
    private val user: UUID = UUID.randomUUID()
    private val marker = GoogleDriveWriter.marker(namespace, "GW")
    private val token = "synthetic-token"
    private val allServices = mapOf(
        "DRIVE" to setOf(C_DRIVE), "CALENDAR" to setOf(C_CALENDAR), "GMAIL" to setOf(C_GMAIL),
        "GMAIL_DRAFTS" to setOf(C_COMPOSE), "CALENDAR_WRITE" to setOf(C_EVENTS), "DRIVE_WRITE" to setOf(C_FILE),
    )

    private fun context(services: Map<String, Set<String>> = allServices, scope: String = services.values.flatten().joinToString(" ")) = ToolContext(
        namespace, user, "user@example.test", emptyList(),
        credentialProvider = {
            Credential(userId = user, authSettingId = UUID.randomUUID(), credentialType = CredentialType.OAUTH_TOKENS,
                data = mapOf("accessToken" to token, "scope" to scope))
        },
        authSettingName = "GOOGLE", connectionCapability = FakeCapability(services = services, endpoints = endpoints))

    private fun provider(world: GoogleWorld) = GoogleWorkspaceToolProvider(
        { _ -> mcpFor?.invoke(world) ?: McpTransport { _, _, _, _ -> error("no MCP server in this backend") } },
        { _ -> transportFor(world) },
    )

    private suspend fun GoogleWorld.call(tool: String, config: String, args: String = "{}", bound: ToolContext = context()): ToolExecutionResult =
        provider(this)
            .provideTools(mapper.readTree(config), "GW", bound)
            .single { it.name == "GW__$tool" }
            .executeWithJson(args, bound)

    private fun json(result: ToolExecutionResult): JsonNode {
        result.success shouldBe true
        return mapper.readTree(result.output)
    }

    private fun expectJson(result: ToolExecutionResult, expected: String) {
        json(result) shouldBe mapper.readTree(expected)
    }

    /** A refusal: its stable code, and nothing of what Google answered nor of the credential. */
    private fun ToolExecutionResult.refusedAs(code: String, vararg hidden: String) {
        success shouldBe false
        errorType shouldBe code
        output shouldNotContain "SECRET"
        output shouldNotContain token
        hidden.forEach { output shouldNotContain it }
    }

    /** A behaviour that differs by backend on purpose: [expected] says what each one must do. */
    private suspend fun divergence(reason: String, expected: suspend (Backend) -> Unit) {
        check(reason.isNotBlank())
        expected(backend)
    }

    private val myDrive = """{"drive":{"enabled":true,"allowMyDrive":true}}"""
    private fun drives(allowed: String, blocked: String = "") =
        """{"drive":{"enabled":true,"allowedSharedDriveIds":[$allowed]""" + (if (blocked.isEmpty()) "" else ""","blockedSharedDriveIds":[$blocked]""") + "}}"
    private val exchange = Files.createTempDirectory("gw-contract")
    private val exchangePath = exchange.toString().replace("\\", "\\\\")
    private val myDriveWithDownloads = """{"drive":{"enabled":true,"allowMyDrive":true,"downloadDirectory":"$exchangePath"}}"""
    private val calendars = """{"calendar":{"enabled":true,"allowMyCalendar":true,"allowedCalendarIds":["team@group.calendar.google.com"]}}"""
    private val teamOnly = """{"calendar":{"enabled":true,"allowedCalendarIds":["team@group.calendar.google.com"]}}"""
    private val mailbox = """{"gmail":{"enabled":true}}"""
    private val labelled = """{"gmail":{"enabled":true,"requiredLabelIds":["Label_ok"]}}"""
    private val drafts = """{"gmailDrafts":{"enabled":true}}"""
    private val companyDrafts = """{"gmailDrafts":{"enabled":true,"connectedAccountDomains":["whoz.com"]}}"""
    private val events = """{"calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["whoz.com"]}}"""
    /** DRIVE_A is read-only, DRIVE_B is writable. */
    private val uploads = """{"drive":{"enabled":true,"allowedSharedDriveIds":["DRIVE_A","DRIVE_B"],"downloadDirectory":"$exchangePath"},
        "driveWrite":{"enabled":true,"writableSharedDriveIds":["DRIVE_B"]}}"""

    init {
        // -------------------------------------------------------------------------------------------------------
        // What an agent sees: the tools and their arguments
        // -------------------------------------------------------------------------------------------------------

        "[$backend] every service enabled exposes exactly these tools, with these arguments" {
            val all = """{"drive":{"enabled":true,"allowedSharedDriveIds":["DRIVE_B"]},"calendar":{"enabled":true,"allowMyCalendar":true},
                "gmail":{"enabled":true},"gmailDrafts":{"enabled":true},
                "calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["whoz.com"]},
                "driveWrite":{"enabled":true,"writableSharedDriveIds":["DRIVE_B"]}}"""
            val tools = provider(GoogleWorld()).provideTools(mapper.readTree(all), "GW", context())
            val surface = tools.associate { tool ->
                val schema = mapper.readTree(tool.inputSchema)
                tool.name to (schema.get("properties").propertyNames().toSet() to schema.get("required").values().map { it.stringValue() }.toSet())
            }
            surface shouldBe mapOf(
                "GW__drive_list" to (setOf("query", "fullText", "mimeType", "folderId") to emptySet<String>()),
                "GW__drive_metadata" to (setOf("fileId") to setOf("fileId")),
                "GW__drive_read" to (setOf("fileId", "format") to setOf("fileId")),
                "GW__calendar_events" to (setOf("calendarId", "timeMin", "timeMax") to setOf("calendarId", "timeMin", "timeMax")),
                "GW__calendar_event" to (setOf("calendarId", "eventId") to setOf("calendarId", "eventId")),
                "GW__gmail_search" to (setOf("query") to emptySet<String>()),
                "GW__gmail_metadata" to (setOf("messageId") to setOf("messageId")),
                "GW__gmail_read" to (setOf("messageId") to setOf("messageId")),
                "GW__gmail_draft_list" to (setOf("query") to emptySet<String>()),
                "GW__gmail_draft_read" to (setOf("draftId") to setOf("draftId")),
                "GW__gmail_draft_create" to (setOf("to", "cc", "subject", "body") to setOf("to", "subject", "body")),
                "GW__calendar_event_create" to (setOf("calendarId", "summary", "description", "location", "start", "end", "timeZone", "attendees")
                    to setOf("calendarId", "summary", "start", "end")),
                "GW__drive_upload" to (setOf("name", "source", "content", "mimeType", "folderId", "driveId") to setOf("name")),
                "GW__drive_update" to (setOf("fileId", "source", "content", "name") to setOf("fileId")),
            )
            tools.forEach { mapper.readTree(it.inputSchema).get("additionalProperties").booleanValue() shouldBe false }
        }

        // -------------------------------------------------------------------------------------------------------
        // Drive: the answers, field for field
        // -------------------------------------------------------------------------------------------------------

        "[$backend] drive_metadata answers the projected metadata of an allowed file, nothing more" {
            val world = GoogleWorld().apply { file("f1", "Notes.txt", text = "Hello", parent = "SECRET_PARENT") }
            expectJson(world.call("drive_metadata", myDrive, """{"fileId":"f1"}"""),
                """{"id":"f1","name":"Notes.txt","mimeType":"text/plain","size":"5","modifiedTime":"2026-11-27T10:00:00Z",
                "webViewLink":"https://drive.google.com/file/d/f1/view"}""")
        }
        "[$backend] drive_list answers the allowed files of every allowed shared drive and of my own My Drive" {
            val world = GoogleWorld().apply {
                file("a1", "Plan A", drive = "DRIVE_A", text = "aa")
                file("b1", "Plan B", drive = "DRIVE_B", text = "bb")
                file("m1", "Mine", text = "mm")
                file("s1", "SECRET shared with me", ownedByMe = false)
                file("x1", "SECRET of another drive", drive = "DRIVE_X")
            }
            val listed = json(world.call("drive_list", """{"drive":{"enabled":true,"allowMyDrive":true,"allowedSharedDriveIds":["DRIVE_A","DRIVE_B"]}}"""))
            listed.get("files").values().map { it.get("id").stringValue() }.toSet() shouldBe setOf("a1", "b1", "m1")
            listed.get("files").values().first { it.get("id").stringValue() == "a1" } shouldBe mapper.readTree(
                """{"id":"a1","name":"Plan A","mimeType":"text/plain","size":"2","modifiedTime":"2026-11-27T10:00:00Z",
                "webViewLink":"https://drive.google.com/file/d/a1/view"}""")
            listed.toString() shouldNotContain "SECRET"
        }
        "[$backend] drive_read answers a text file inline" {
            val world = GoogleWorld().apply { file("f1", "Notes.txt", text = "Hello") }
            expectJson(world.call("drive_read", myDrive, """{"fileId":"f1"}"""),
                """{"id":"f1","name":"Notes.txt","mimeType":"text/plain","text":"Hello"}""")
        }
        "[$backend] drive_read answers a Google Doc as Markdown by default" {
            val world = GoogleWorld().apply { googleDoc("d1", mapOf("text/markdown" to "# Title", "text/plain" to "Title")) }
            expectJson(world.call("drive_read", myDrive, """{"fileId":"d1"}"""),
                """{"id":"d1","name":"Doc d1","mimeType":"application/vnd.google-apps.document","format":"text/markdown","text":"# Title"}""")
        }
        "[$backend] drive_read exports in a format Google offers for the type, and refuses another without fetching" {
            val world = GoogleWorld().apply { googleDoc("d1", mapOf("text/markdown" to "# Title", "text/plain" to "Title")) }
            json(world.call("drive_read", myDrive, """{"fileId":"d1","format":"text/plain"}""")).get("text").textValue() shouldBe "Title"
            world.calls.clear()
            world.call("drive_read", myDrive, """{"fileId":"d1","format":"image/png"}""").refusedAs("INVALID_INPUT")
            world.calls.none { it.startsWith("drive.content") } shouldBe true
        }
        "[$backend] a binary file is saved to the case exchange, as it is" {
            val pdf = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x00, 0xFF.toByte())
            val world = GoogleWorld().apply { file("p1", "Report.pdf", "application/pdf", bytes = pdf) }
            val answer = json(world.call("drive_read", myDriveWithDownloads, """{"fileId":"p1"}"""))
            answer.get("savedTo").textValue() shouldBe "google-drive/p1-Report.pdf"
            answer.get("bytes").intValue() shouldBe pdf.size
            Files.readAllBytes(exchange.resolve("google-drive/p1-Report.pdf")).toList() shouldBe pdf.toList()
        }
        "[$backend] a binary file without a download folder is refused before its content is fetched" {
            val world = GoogleWorld().apply { file("p1", "Report.pdf", "application/pdf", bytes = byteArrayOf(1, 2)) }
            world.call("drive_read", myDrive, """{"fileId":"p1"}""").refusedAs("UNSUPPORTED")
            world.calls.none { it.startsWith("drive.content") } shouldBe true
        }
        "[$backend] long text is truncated with a marker without a download folder" {
            val world = GoogleWorld().apply { file("f1", "Long.txt", text = "line\n".repeat(10_000)) }
            val answer = json(world.call("drive_read", myDrive, """{"fileId":"f1"}"""))
            answer.get("truncated").booleanValue() shouldBe true
            answer.get("text").textValue() shouldContain "[truncated: showing"
        }

        // -------------------------------------------------------------------------------------------------------
        // Drive: default deny
        // -------------------------------------------------------------------------------------------------------

        "[$backend] a file of a blocked or unlisted shared drive is refused, without its name" {
            val world = GoogleWorld().apply {
                file("b1", "SECRET blocked", drive = "DRIVE_B")
                file("x1", "SECRET unlisted", drive = "DRIVE_X")
            }
            listOf("b1", "x1").forEach { id ->
                world.call("drive_metadata", drives("\"DRIVE_A\"", "\"DRIVE_B\""), """{"fileId":"$id"}""").refusedAs("POLICY_DENIED")
                world.call("drive_read", drives("\"DRIVE_A\"", "\"DRIVE_B\""), """{"fileId":"$id"}""").refusedAs("POLICY_DENIED")
            }
            world.calls.none { it.startsWith("drive.content") } shouldBe true
        }
        "[$backend] My Drive is closed unless allowed, and opens only on the files I own" {
            val world = GoogleWorld().apply {
                file("m1", "SECRET mine")
                file("s1", "SECRET shared with me", ownedByMe = false)
            }
            world.call("drive_metadata", drives("\"DRIVE_A\""), """{"fileId":"m1"}""").refusedAs("POLICY_DENIED")
            world.call("drive_metadata", myDrive, """{"fileId":"s1"}""").refusedAs("POLICY_DENIED")
            world.call("drive_metadata", myDrive, """{"fileId":"m1"}""").success shouldBe true
        }
        "[$backend] a trashed file is not visible" {
            val world = GoogleWorld().apply { file("t1", "SECRET trashed", trashed = true) }
            world.call("drive_metadata", myDrive, """{"fileId":"t1"}""").refusedAs("POLICY_DENIED")
        }
        "[$backend] a shortcut is read as its target when the target passes, and refused without its name when not" {
            val world = GoogleWorld().apply {
                file("t1", "Target", drive = "DRIVE_A", text = "target text")
                file("t2", "SECRET target", drive = "DRIVE_X", text = "SECRET content")
                shortcut("s1", "t1", drive = "DRIVE_A")
                shortcut("s2", "t2", drive = "DRIVE_A", name = "SECRET link")
            }
            json(world.call("drive_read", drives("\"DRIVE_A\""), """{"fileId":"s1"}""")).get("text").textValue() shouldBe "target text"
            world.call("drive_metadata", drives("\"DRIVE_A\""), """{"fileId":"s2"}""").refusedAs("POLICY_DENIED")
            world.call("drive_read", drives("\"DRIVE_A\""), """{"fileId":"s2"}""").refusedAs("POLICY_DENIED")
        }
        "[$backend] a list leaves out a shortcut to a denied or missing target, and never shows the target ID" {
            val world = GoogleWorld().apply {
                file("f1", "Plain", drive = "DRIVE_A")
                file("t2", "SECRET target", drive = "DRIVE_X")
                shortcut("s1", "gone", drive = "DRIVE_A", name = "Broken link")
                shortcut("s2", "t2", drive = "DRIVE_A", name = "Denied link")
            }
            val listed = json(world.call("drive_list", drives("\"DRIVE_A\"")))
            listed.get("files").values().map { it.get("id").stringValue() } shouldBe listOf("f1")
            listed.toString() shouldNotContain "t2"
        }
        "[$backend] a folder is browsed only once it passes the policy, and only its own files are listed" {
            val world = GoogleWorld().apply {
                folder("fa", drive = "DRIVE_A")
                folder("fx", drive = "DRIVE_X")
                file("in", "Inside", drive = "DRIVE_A", parent = "fa")
                file("out", "Outside", drive = "DRIVE_A")
            }
            json(world.call("drive_list", drives("\"DRIVE_A\""), """{"folderId":"fa"}""")).get("files").values().map { it.get("id").stringValue() } shouldBe listOf("in")
            world.calls.clear()
            world.call("drive_list", drives("\"DRIVE_A\""), """{"folderId":"fx"}""").refusedAs("POLICY_DENIED")
            world.calls.none { it == "drive.list" } shouldBe true
        }
        "[$backend] a keyword, a content term and a MIME type narrow a list, and a quote cannot break out of the query" {
            val world = GoogleWorld().apply {
                file("f1", "Budget 2026", drive = "DRIVE_A", text = "numbers")
                file("f2", "Notes", drive = "DRIVE_A", text = "the budget is it's fine")
                file("f3", "Other", drive = "DRIVE_A", text = "nothing")
                file("f4", "Budget.pdf", "application/pdf", drive = "DRIVE_A")
            }
            json(world.call("drive_list", drives("\"DRIVE_A\""), """{"query":"budget","mimeType":"text/plain"}"""))
                .get("files").values().map { it.get("id").stringValue() }.toSet() shouldBe setOf("f1", "f2")
            json(world.call("drive_list", drives("\"DRIVE_A\""), """{"fullText":"it's"}""")).get("files").values().map { it.get("id").stringValue() } shouldBe listOf("f2")
            world.calls.clear()
            world.call("drive_list", drives("\"DRIVE_A\""), """{"mimeType":"x' or '1'='1"}""").refusedAs("INVALID_INPUT")
            world.calls shouldBe emptyList()
        }
        "[$backend] a list over its item budget fails as a whole, and what the policy hides does not count" {
            val world = GoogleWorld().apply {
                (1..3).forEach { file("a$it", "Visible $it", drive = "DRIVE_A") }
            }
            world.call("drive_list", """{"drive":{"enabled":true,"allowedSharedDriveIds":["DRIVE_A"]},"maxItems":2}""").refusedAs("LIMIT_EXCEEDED", "Visible")
            val hidden = GoogleWorld().apply {
                file("m1", "Mine")
                (1..60).forEach { file("s$it", "Shared $it", ownedByMe = false) }
            }
            json(hidden.call("drive_list", """{"drive":{"enabled":true,"allowMyDrive":true},"maxItems":3}""")).get("files").values().map { it.get("id").stringValue() } shouldBe listOf("m1")
        }
        "[$backend] a list over its page budget fails as a whole" {
            val world = GoogleWorld().apply {
                pageSize = 1
                (1..3).forEach { file("a$it", "Visible $it", drive = "DRIVE_A") }
            }
            world.call("drive_list", """{"drive":{"enabled":true,"allowedSharedDriveIds":["DRIVE_A"]},"maxPages":2}""").refusedAs("LIMIT_EXCEEDED", "Visible")
            json(world.call("drive_list", """{"drive":{"enabled":true,"allowedSharedDriveIds":["DRIVE_A"]},"maxPages":3}""")).get("files").size() shouldBe 3
        }
        "[$backend] the page budget applies to each drive asked: more drives than maxPages still list" {
            val world = GoogleWorld().apply {
                listOf("DRIVE_A", "DRIVE_B", "DRIVE_C").forEach { file("f_$it", "File of $it", drive = it) }
            }
            json(world.call("drive_list", """{"drive":{"enabled":true,"allowedSharedDriveIds":["DRIVE_A","DRIVE_B","DRIVE_C"]},"maxPages":1}"""))
                .get("files").values().map { it.get("id").stringValue() }.sorted() shouldBe listOf("f_DRIVE_A", "f_DRIVE_B", "f_DRIVE_C")
        }
        "[$backend] a file moved out of the allowed drives while it is read is neither returned nor written" {
            val world = GoogleWorld().apply {
                file("f1", "Moving", drive = "DRIVE_A", text = "SECRET content")
                afterContent = { it.sharedDrive = "DRIVE_X" }
            }
            world.call("drive_read", drives("\"DRIVE_A\""), """{"fileId":"f1"}""").refusedAs("POLICY_DENIED")
        }
        "[$backend] a file that changed while it is read is refused, asking to read it again" {
            val world = GoogleWorld().apply {
                file("f1", "Before", text = "SECRET content")
                afterContent = { it.name = "After" }
            }
            world.call("drive_read", myDrive, """{"fileId":"f1"}""").refusedAs("UPSTREAM_ERROR")
        }

        // -------------------------------------------------------------------------------------------------------
        // Calendar
        // -------------------------------------------------------------------------------------------------------

        val window = """"timeMin":"2026-01-01T00:00:00Z","timeMax":"2026-01-08T00:00:00Z""""
        "[$backend] calendar_events answers the projected events of the window, never attendees, organizer or links" {
            val world = GoogleWorld().apply {
                event("primary", "e1", "Standup", "2026-01-02T09:00:00Z", "2026-01-02T09:15:00Z", attendees = listOf("ATTENDEE@example.test"), description = "Daily")
                event("primary", "e2", "Too late", "2026-02-02T09:00:00Z", "2026-02-02T10:00:00Z")
            }
            val answer = world.call("calendar_events", calendars, """{"calendarId":"primary",$window}""")
            expectJson(answer, """{"events":[{"id":"e1","summary":"Standup","description":"Daily","status":"confirmed",
                "start":{"dateTime":"2026-01-02T09:00:00Z"},"end":{"dateTime":"2026-01-02T09:15:00Z"}}]}""")
            answer.output shouldNotContain "ATTENDEE"
            answer.output shouldNotContain "ORGANIZER"
        }
        "[$backend] calendar_event answers one event of an allowed calendar" {
            val world = GoogleWorld().apply { event("team@group.calendar.google.com", "e1", "Review", "2026-01-02T14:00:00Z", "2026-01-02T15:00:00Z") }
            expectJson(world.call("calendar_event", calendars, """{"calendarId":"team@group.calendar.google.com","eventId":"e1"}"""),
                """{"id":"e1","summary":"Review","status":"confirmed","start":{"dateTime":"2026-01-02T14:00:00Z"},"end":{"dateTime":"2026-01-02T15:00:00Z"}}""")
        }
        "[$backend] an unlisted calendar, or primary when my calendar is not allowed, is refused without asking Google" {
            val world = GoogleWorld().apply { event("other@example.test", "e1", "SECRET", "2026-01-02T14:00:00Z", "2026-01-02T15:00:00Z") }
            world.call("calendar_event", calendars, """{"calendarId":"other@example.test","eventId":"e1"}""").refusedAs("POLICY_DENIED")
            world.call("calendar_events", teamOnly, """{"calendarId":"primary",$window}""").refusedAs("INVALID_INPUT")
            world.calls shouldBe emptyList()
        }
        "[$backend] a window longer than 31 days, or reversed, is refused without asking Google" {
            val world = GoogleWorld()
            world.call("calendar_events", calendars, """{"calendarId":"primary","timeMin":"2026-01-01T00:00:00Z","timeMax":"2026-02-01T00:00:00.000000001Z"}""").refusedAs("INVALID_INPUT")
            world.call("calendar_events", calendars, """{"calendarId":"primary","timeMin":"2026-01-08T00:00:00Z","timeMax":"2026-01-01T00:00:00Z"}""").refusedAs("INVALID_INPUT")
            world.calls shouldBe emptyList()
            world.call("calendar_events", calendars, """{"calendarId":"primary","timeMin":"2026-01-01T00:00:00Z","timeMax":"2026-02-01T00:00:00Z"}""").success shouldBe true
        }

        // -------------------------------------------------------------------------------------------------------
        // Gmail
        // -------------------------------------------------------------------------------------------------------

        // Divergence: the REST API gives the Date header as written in the mail, the MCP server an RFC 3339 instant.
        val mailDate = if (backend == Backend.REST) "Mon, 1 Dec 2026 10:00:00 +0000" else "2026-12-01T10:00:00Z"
        val headersOf = { id: String, subject: String ->
            """{"id":"$id","headers":{"subject":"$subject","from":"sender@example.test","to":"connected@example.test","date":"$mailDate"}}"""
        }
        "[$backend] gmail_metadata answers the four headers, never the snippet, thread or other headers" {
            val world = GoogleWorld().apply { message("m1", "Hello") }
            val answer = world.call("gmail_metadata", mailbox, """{"messageId":"m1"}""")
            expectJson(answer, headersOf("m1", "Hello"))
            answer.output shouldNotContain "SNIPPET"
            answer.output shouldNotContain "t-m1"
        }
        "[$backend] gmail_read answers the headers and the text of a plain-text message" {
            val world = GoogleWorld().apply { message("m1", "Hello", body = "Plain body") }
            val expected = mapper.readTree(headersOf("m1", "Hello")) as tools.jackson.databind.node.ObjectNode
            json(world.call("gmail_read", mailbox, """{"messageId":"m1"}""")) shouldBe expected.put("text", "Plain body")
        }
        "[$backend] gmail_search answers the matching messages, narrowed by the required labels on the live message" {
            val world = GoogleWorld().apply {
                message("m1", "Invoice paid", labels = listOf("INBOX", "Label_ok"))
                message("m2", "SECRET invoice", labels = listOf("INBOX"))
                message("m3", "Lunch", labels = listOf("Label_ok"))
            }
            expectJson(world.call("gmail_search", labelled, """{"query":"invoice"}"""), """{"messages":[${headersOf("m1", "Invoice paid")}]}""")
            json(world.call("gmail_search", mailbox, """{"query":"invoice"}""")).get("messages").values().map { it.get("id").stringValue() }.toSet() shouldBe setOf("m1", "m2")
        }
        "[$backend] a message without every required label is refused on a direct read" {
            val world = GoogleWorld().apply { message("m2", "SECRET subject", labels = listOf("INBOX"), body = "SECRET body") }
            world.call("gmail_metadata", labelled, """{"messageId":"m2"}""").refusedAs("POLICY_DENIED")
            world.call("gmail_read", labelled, """{"messageId":"m2"}""").refusedAs("POLICY_DENIED")
        }
        "[$backend] gmail_read of an HTML message" {
            val world = GoogleWorld().apply { message("m1", "Newsletter", body = "Readable text", html = true) }
            divergence("decision (a): Google MCP converts HTML to text, the structure of the message is no longer visible") { backend ->
                val answer = world.call("gmail_read", mailbox, """{"messageId":"m1"}""")
                when (backend) {
                    Backend.REST -> answer.refusedAs("UNSUPPORTED")
                    Backend.MCP -> json(answer).get("text").textValue() shouldBe "Readable text"
                }
            }
        }
        "[$backend] gmail_read of a message with an attachment never gives the attachment" {
            val world = GoogleWorld().apply { message("m1", "With file", body = "See attached", attachment = true) }
            divergence("decision (a): the text is read, attachments stay out of the answer") { backend ->
                val answer = world.call("gmail_read", mailbox, """{"messageId":"m1"}""")
                answer.output shouldNotContain "ATTACHMENT-NAME"
                answer.output shouldNotContain "ATT1"
                when (backend) {
                    Backend.REST -> answer.refusedAs("UNSUPPORTED")
                    Backend.MCP -> json(answer).get("text").textValue() shouldBe "See attached"
                }
            }
        }

        // -------------------------------------------------------------------------------------------------------
        // Gmail: reading drafts
        // -------------------------------------------------------------------------------------------------------

        "[$backend] gmail_draft_list answers the drafts of the mailbox with their four headers, never their text" {
            val world = GoogleWorld().apply {
                savedDraft("d1", "Proposal", body = "SECRET draft text")
                savedDraft("d2", "Follow-up")
                message("m1", "A received mail")
            }
            val answer = world.call("gmail_draft_list", mailbox)
            json(answer).get("drafts").values().map { it.get("id").stringValue() } shouldBe listOf("d1", "d2")
            json(answer).get("drafts").values().first().get("headers").get("subject").stringValue() shouldBe "Proposal"
            answer.output shouldNotContain "SECRET"
            answer.output shouldNotContain "m1"
            json(world.call("gmail_draft_list", mailbox, """{"query":"follow"}""")).get("drafts").values().map { it.get("id").stringValue() } shouldBe listOf("d2")
        }
        "[$backend] gmail_draft_read answers the headers and the text of a draft, under its draft ID" {
            val world = GoogleWorld().apply { savedDraft("d1", "Proposal", to = "client@example.test", body = "Dear client") }
            val answer = json(world.call("gmail_draft_read", mailbox, """{"draftId":"d1"}"""))
            answer.get("id").textValue() shouldBe "d1"
            answer.get("headers").get("subject").textValue() shouldBe "Proposal"
            answer.get("headers").get("to").textValue() shouldBe "client@example.test"
            answer.get("text").textValue() shouldBe "Dear client"
            world.call("gmail_draft_read", mailbox, """{"draftId":"gone"}""").refusedAs("NOT_FOUND")
        }
        "[$backend] drafts follow the required labels: a draft without them is neither listed nor read" {
            val world = GoogleWorld().apply {
                savedDraft("d1", "Labelled", labels = listOf("DRAFT", "Label_ok"))
                savedDraft("d2", "SECRET unlabelled", body = "SECRET body")
            }
            json(world.call("gmail_draft_list", labelled)).get("drafts").values().map { it.get("id").stringValue() } shouldBe listOf("d1")
            world.call("gmail_draft_read", labelled, """{"draftId":"d2"}""").refusedAs("POLICY_DENIED")
        }

        // -------------------------------------------------------------------------------------------------------
        // Gmail drafts
        // -------------------------------------------------------------------------------------------------------

        "[$backend] a draft is created with what the agent gave, and never sent" {
            val world = GoogleWorld()
            val answer = world.call("gmail_draft_create", drafts,
                """{"to":"alice@whoz.com, Bob@Client.COM","cc":"carol@whoz.com","subject":"Point projet","body":"Bonjour,\nvoici le point."}""")
            expectJson(answer, """{"draftId":"r1","sent":false,"note":"Draft created in Gmail, not sent. The user reviews and sends it from Gmail."}""")
            world.drafts shouldBe listOf(WorldDraft(listOf("alice@whoz.com", "Bob@client.com"), listOf("carol@whoz.com"), "Point projet", "Bonjour,\nvoici le point."))
            answer.metadata[GoogleWriter.AUDIT_CREATED_ID] shouldBe "r1"
            answer.metadata[GoogleWriter.AUDIT_RECIPIENT_DOMAINS] shouldBe "client.com,whoz.com"
        }
        "[$backend] a header cannot be injected through a draft, and nothing is created" {
            val world = GoogleWorld()
            listOf(
                """{"to":"a@whoz.com","subject":"Hi\r\nBcc: spy@evil.test","body":"x"}""",
                """{"to":"a@whoz.com\r\nBcc: spy@evil.test","subject":"Hi","body":"x"}""",
                """{"to":"Alice <a@whoz.com>","subject":"Hi","body":"x"}""",
            ).forEach { args -> world.call("gmail_draft_create", drafts, args).refusedAs("INVALID_INPUT") }
            listOf("bcc", "send", "threadId", "attachments").forEach { key ->
                world.call("gmail_draft_create", drafts, """{"to":"a@whoz.com","subject":"Hi","body":"x","$key":"x"}""").refusedAs("UNSUPPORTED")
            }
            world.calls shouldBe emptyList()
            world.drafts shouldBe emptyList()
        }
        "[$backend] with connected account domains, a personal account cannot create a draft" {
            val world = GoogleWorld().apply { account = "someone@gmail.com" }
            world.call("gmail_draft_create", companyDrafts, """{"to":"a@whoz.com","subject":"Hi","body":"x"}""").refusedAs("POLICY_DENIED", "gmail.com")
            world.drafts shouldBe emptyList()
            world.account = "charles.monot@whoz.com"
            world.call("gmail_draft_create", companyDrafts, """{"to":"a@whoz.com","subject":"Hi","body":"x"}""")
                .metadata[GoogleWriter.AUDIT_ACCOUNT_DOMAIN] shouldBe "whoz.com"
            world.drafts.size shouldBe 1
        }

        // -------------------------------------------------------------------------------------------------------
        // Calendar events
        // -------------------------------------------------------------------------------------------------------

        "[$backend] an event is created with guests unable to act, the invitations sent, and a projected answer" {
            val world = GoogleWorld()
            val answer = world.call("calendar_event_create", events,
                """{"calendarId":"primary","summary":"Point projet","start":"2026-05-04T10:00:00+02:00","end":"2026-05-04T11:00:00+02:00","attendees":"alice@whoz.com"}""")
            expectJson(answer, """{"eventId":"created1","calendarId":"primary","htmlLink":"https://calendar.google.com/event?eid=created1",
                "start":{"dateTime":"2026-05-04T10:00:00+02:00"},"end":{"dateTime":"2026-05-04T11:00:00+02:00"},"invited":1}""")
            world.createdEvents shouldBe listOf(WorldCreatedEvent("primary", "Point projet", listOf("alice@whoz.com"),
                guestsCanModify = false, guestsCanInviteOthers = false, invitationsSent = true))
            answer.metadata[GoogleWriter.AUDIT_RECIPIENT_DOMAINS] shouldBe "whoz.com"
        }
        "[$backend] an attendee outside the allowed domains is refused, without the address, and nothing is created" {
            val world = GoogleWorld()
            listOf("bob@client.com", "x@sub.whoz.com", "x@whoz.com.evil.io", "a@whoz.com, b@gmail.com").forEach { attendees ->
                world.call("calendar_event_create", events,
                    """{"calendarId":"primary","summary":"S","start":"2026-05-04T10:00:00Z","end":"2026-05-04T11:00:00Z","attendees":"$attendees"}""")
                    .refusedAs("POLICY_DENIED", "client.com", "evil.io", "gmail.com")
            }
            world.calls shouldBe emptyList()
            world.createdEvents shouldBe emptyList()
        }
        "[$backend] reading a calendar never grants writing to it" {
            val world = GoogleWorld()
            val config = """{"calendar":{"enabled":true,"allowedCalendarIds":["team@group.calendar.google.com"]},
                "calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["whoz.com"]}}"""
            world.call("calendar_event_create", config, """{"calendarId":"team@group.calendar.google.com","summary":"S","start":"2026-05-04","end":"2026-05-05"}""")
                .refusedAs("POLICY_DENIED")
            world.createdEvents shouldBe emptyList()
        }

        // -------------------------------------------------------------------------------------------------------
        // Drive uploads
        // -------------------------------------------------------------------------------------------------------

        "[$backend] a new file is uploaded to the writable drive, marked as uploaded by this integration" {
            val world = GoogleWorld().apply { sharedDrive("DRIVE_A"); sharedDrive("DRIVE_B") }
            val answer = world.call("drive_upload", uploads, """{"name":"Notes.md","content":"hello"}""")
            expectJson(answer, """{"fileId":"up1","name":"Notes.md","mimeType":"text/markdown","webViewLink":"https://drive.google.com/file/d/up1/view",
                "bytes":5,"note":"Uploaded. drive_update can replace the content of this file later."}""")
            val uploaded = world.files.getValue("up1")
            uploaded.sharedDrive shouldBe "DRIVE_B"
            uploaded.text shouldBe "hello"
            uploaded.appMarker shouldBe marker
            answer.metadata[GoogleWriter.AUDIT_CREATED_ID] shouldBe "up1"
            answer.metadata[GoogleWriter.AUDIT_DRIVE_ID] shouldBe "DRIVE_B"
        }
        "[$backend] a read-only drive, or a folder of one, never receives a file" {
            val world = GoogleWorld().apply { folder("fa", drive = "DRIVE_A") }
            world.call("drive_upload", uploads, """{"name":"x.txt","content":"x","driveId":"DRIVE_A"}""").refusedAs("POLICY_DENIED")
            world.call("drive_upload", uploads, """{"name":"x.txt","content":"x","folderId":"fa"}""").refusedAs("POLICY_DENIED")
            world.calls.none { it == "drive.upload" } shouldBe true
        }
        "[$backend] a file this integration uploaded is updated, and is marked editable when read" {
            val world = GoogleWorld().apply { file("f1", "Notes.md", "text/markdown", drive = "DRIVE_B", text = "v1", uploadedBy = marker) }
            divergence("the Drive MCP server gives no application properties: reads cannot tell which files this integration uploaded") { backend ->
                json(world.call("drive_metadata", uploads, """{"fileId":"f1"}""")).has("editable") shouldBe (backend == Backend.REST)
            }
            expectJson(world.call("drive_update", uploads, """{"fileId":"f1","content":"v2"}"""),
                """{"fileId":"f1","name":"Notes.md","mimeType":"text/markdown","webViewLink":"https://drive.google.com/file/d/f1/view","bytes":2,"updated":true}""")
            world.files.getValue("f1").text shouldBe "v2"
        }
        "[$backend] a file written by a person, or by another integration, is never updated" {
            val world = GoogleWorld().apply {
                file("p1", "Person.md", "text/markdown", drive = "DRIVE_B", text = "original")
                file("o1", "Other.md", "text/markdown", drive = "DRIVE_B", text = "original", uploadedBy = "$namespace/OTHER")
                file("a1", "ReadOnly.md", "text/markdown", drive = "DRIVE_A", text = "original", uploadedBy = marker)
            }
            listOf("p1", "o1", "a1").forEach { id ->
                world.call("drive_update", uploads, """{"fileId":"$id","content":"overwritten"}""").refusedAs("POLICY_DENIED")
                world.files.getValue(id).text shouldBe "original"
                json(world.call("drive_metadata", uploads, """{"fileId":"$id"}""")).has("editable") shouldBe false
            }
            world.calls.none { it.startsWith("drive.update") } shouldBe true
        }

        // -------------------------------------------------------------------------------------------------------
        // Failures of Google and credential echoes
        // -------------------------------------------------------------------------------------------------------

        "[$backend] a failure of Google is a stable code, never its answer nor the token" {
            val world = GoogleWorld().apply { file("f1", "Notes.txt") }
            listOf(400, 401, 403, 429, 500).forEach { status ->
                world.fail("drive.get:f1", status)
                world.call("drive_metadata", myDrive, """{"fileId":"f1"}""").refusedAs("UPSTREAM_ERROR")
            }
        }
        "[$backend] a file Google does not find is NOT_FOUND" {
            GoogleWorld().call("drive_metadata", myDrive, """{"fileId":"gone"}""").refusedAs("NOT_FOUND")
        }
        "[$backend] an answer that carries the credential is never returned" {
            val world = GoogleWorld().apply { file("f1", token) }
            world.call("drive_metadata", myDrive, """{"fileId":"f1"}""").refusedAs("UPSTREAM_ERROR")
        }
        "[$backend] a grant missing the scope of the service sends nothing" {
            val world = GoogleWorld().apply { file("f1", "Notes.txt") }
            world.call("drive_metadata", myDrive, """{"fileId":"f1"}""", context(scope = C_CALENDAR)).refusedAs("AUTH_MISSING")
            world.calls shouldBe emptyList()
        }
    }
}

/** The contract against the Google REST APIs: the reference behaviour the MCP backend must keep. */
class RestContractSpec : GoogleWorkspaceContract(Backend.REST, { world -> RestEmulator(world) })

/**
 * The same contract against the MCP servers of Google, for every service that has one. Drive uploads stay on the REST
 * API (the Drive MCP server cannot tell which files an integration uploaded), so both emulators share the world.
 */
class McpContractSpec : GoogleWorkspaceContract(
    Backend.MCP, { world -> RestEmulator(world) }, { world -> McpEmulator(world) },
    mapOf(
        "DRIVE" to "https://drivemcp.googleapis.com/mcp/v1self",
        "CALENDAR" to "https://calendarmcp.googleapis.com/mcp/v1self",
        "CALENDAR_WRITE" to "https://calendarmcp.googleapis.com/mcp/v1self",
        "GMAIL" to "https://gmailmcp.googleapis.com/mcp/v1self",
        "GMAIL_DRAFTS" to "https://gmailmcp.googleapis.com/mcp/v1self",
    ),
)
