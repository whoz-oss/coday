package io.whozoss.agentos.plugins.google

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.auth.ConnectionCapability
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.credential.CredentialType
import java.util.UUID

// The scopes and the origin below are test fixtures standing for the host's server configuration: the plugin has no
// copy of them, it reads whatever the capability says.
private const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.readonly"
private const val CALENDAR_SCOPE = "https://www.googleapis.com/auth/calendar.readonly"
private const val GMAIL_SCOPE = "https://www.googleapis.com/auth/gmail.readonly"
private const val ORIGIN = "https://www.googleapis.com:443"

internal class FakeCapability(
    var services: Map<String, Set<String>> = mapOf("DRIVE" to setOf(DRIVE_SCOPE), "CALENDAR" to setOf(CALENDAR_SCOPE), "GMAIL" to setOf(GMAIL_SCOPE)),
    var origins: Set<String> = setOf(ORIGIN),
    var endpoints: Map<String, String> = emptyMap(),
) : ConnectionCapability {
    override fun authorize(destination: String): Credential? = null
    override fun requireActive() {}
    override fun allowedServiceScopes(): Map<String, Set<String>> = services
    override fun allowedResourceOrigins(): Set<String> = origins
    override fun allowedServiceEndpoints(): Map<String, String> = endpoints
}

class GoogleWorkspaceUnitSpec : StringSpec({
    val mapper = jacksonObjectMapper()
    val user = UUID.randomUUID()
    val allScopes = "$DRIVE_SCOPE $CALENDAR_SCOPE $GMAIL_SCOPE"
    fun credential(scope: String?, owner: UUID = user) = Credential(userId = owner, authSettingId = UUID.randomUUID(),
        credentialType = CredentialType.OAUTH_TOKENS, data = buildMap { put("accessToken", "synthetic-token"); if (scope != null) put("scope", scope) })
    val context = ToolContext(UUID.randomUUID(), user, "user@example.test", emptyList(),
        credentialProvider = { credential(allScopes) }, authSettingName = "GOOGLE", connectionCapability = FakeCapability())
    fun provider(responder: (GoogleRequest) -> GoogleResponse) =
        GoogleWorkspaceToolProvider { _ -> GoogleTransport { request, _ -> responder(request) } }
    suspend fun call(operation: String, config: String, args: String, responder: (GoogleRequest) -> GoogleResponse) =
        provider(responder).provideTools(mapper.readTree(config), "GW", context)
            .single { it.name == "GW__$operation" }.executeWithJson(args, context)
    fun response(body: String, type: String = "application/json") = GoogleResponse(200, type, body)
    val myDrive = """{"drive":{"enabled":true,"allowMyDrive":true}}"""
    fun sharedDrive(id: String = "allowed") = """{"drive":{"enabled":true,"allowedSharedDriveIds":["$id"]}}"""
    fun calendarOf(id: String) = """{"calendar":{"enabled":true,"allowedCalendarIds":["$id"]}}"""
    fun gmailOf(vararg labels: String, extra: String = "") =
        """{"gmail":{"enabled":true,"requiredLabelIds":[${labels.joinToString(",") { "\"$it\"" }}]}$extra}"""

    // ---------------------------------------------------------------------------------------------------------
    // Services are opt-in, and what exists comes from the host
    // ---------------------------------------------------------------------------------------------------------

    // The settings form sends null for each field the administrator never touched.
    val untouchedForm = """{"drive":{"enabled":false,"allowedSharedDriveIds":null,"blockedSharedDriveIds":null,"allowMyDrive":false},
        "calendar":{"enabled":false,"allowMyCalendar":null,"allowedCalendarIds":null},"gmail":{"enabled":false,"requiredLabelIds":null},
        "maxPages":null,"maxItems":null,"maxOutputChars":null}"""
    "the untouched form, with null for every field never filled, is a valid configuration with no tool" {
        provider { error("No network") }.provideTools(mapper.readTree(untouchedForm), "GW", context).size shouldBe 0
        provider { error("No network") }.provideTools(mapper.readTree("""{"drive":null,"calendar":null,"gmail":null}"""), "GW", context).size shouldBe 0
    }
    "null lists mean empty: enabling a service then asks for what to read, naming the field, and does not fail on the null" {
        val refused = shouldThrow<GoogleConfigRefused> {
            provider { error("No network") }.provideTools(mapper.readTree(
                """{"drive":{"enabled":true,"allowedSharedDriveIds":null,"blockedSharedDriveIds":null,"allowMyDrive":false}}"""), "GW", context)
        }
        refused.field shouldBe "drive.allowedSharedDriveIds"
        refused.reason shouldBe "is required when Drive is enabled: list at least one shared drive or allow My Drive"
        // One list filled, the others left null by the form: valid.
        provider { error("No network") }.provideTools(mapper.readTree(
            """{"drive":{"enabled":true,"allowedSharedDriveIds":["d"],"blockedSharedDriveIds":null,"allowMyDrive":null}}"""), "GW", context).size shouldBe 3
    }
    "a cleared limit falls back to its default, and a wrong type is still refused" {
        provider { error("No network") }.provideTools(mapper.readTree("""{"maxPages":null,"maxItems":null,"maxOutputChars":null}"""), "GW", context).size shouldBe 0
        shouldThrow<GoogleConfigRefused> { provider { error("No network") }.provideTools(mapper.readTree("""{"maxPages":"3"}"""), "GW", context) }.field shouldBe "maxPages"
        shouldThrow<GoogleConfigRefused> { provider { error("No network") }.provideTools(mapper.readTree("""{"drive":{"allowedSharedDriveIds":"d"}}"""), "GW", context) }.field shouldBe "drive.allowedSharedDriveIds"
    }
    "a list the size of a real drive passes with the default limits, and a refusal of Google tells its HTTP status only" {
        fun file(i: Int) = """{"id":"f$i","name":"File $i","mimeType":"text/plain","driveId":"sd"}"""
        val listed = call("drive_list", sharedDrive("sd"), "{}") { response("{\"files\":[" + (1..60).joinToString(",") { file(it) } + "]}") }
        listed.success shouldBe true
        listed.output.contains("File 60") shouldBe true
        val refused = call("gmail_search", gmailOf("Label_1"), "{}") { GoogleResponse(400, "application/json", "SECRET-BODY synthetic-token") }
        refused.errorType shouldBe "UPSTREAM_ERROR"
        refused.output shouldBe "Google Workspace request refused: UPSTREAM_ERROR (HTTP 400)"
    }
    "what the policy hides does not use the item budget, and My Drive is asked for the files I own only" {
        val queries = mutableListOf<String>()
        fun mine(i: Int) = """{"id":"m$i","name":"Mine $i","mimeType":"text/plain","ownedByMe":true}"""
        fun shared(i: Int) = """{"id":"s$i","name":"Shared $i","mimeType":"text/plain","ownedByMe":false}"""
        val result = call("drive_list", """{"drive":{"enabled":true,"allowMyDrive":true},"maxItems":3}""", "{}") {
            queries.add(it.query.getValue("q"))
            response("{\"files\":[" + ((1..2).map { i -> mine(i) } + (1..60).map { i -> shared(i) }).joinToString(",") + "]}")
        }
        result.success shouldBe true
        result.output.contains("Mine 2") shouldBe true
        result.output.contains("Shared") shouldBe false
        queries.single().endsWith("and 'me' in owners") shouldBe true
    }
    "a shortcut to a file that is gone is left out of the list, and any other failure still fails the list" {
        val shortcut = """{"id":"s1","name":"Link","mimeType":"application/vnd.google-apps.shortcut","driveId":"sd","shortcutDetails":{"targetId":"gone"}}"""
        val plain = """{"id":"f1","name":"Plain","mimeType":"text/plain","driveId":"sd"}"""
        suspend fun list(targetStatus: Int) = call("drive_list", sharedDrive("sd"), "{}") {
            if (it.path == "/drive/v3/files") response("{\"files\":[$plain,$shortcut]}") else GoogleResponse(targetStatus, "", "")
        }
        val gone = list(404)
        gone.success shouldBe true
        gone.output.contains("Plain") shouldBe true
        gone.output.contains("Link") shouldBe false
        list(500).errorType shouldBe "UPSTREAM_ERROR"
    }
    "a file Google does not find is answered NOT_FOUND on a direct read" {
        val result = call("drive_metadata", myDrive, """{"fileId":"gone"}""") { GoogleResponse(404, "", "") }
        result.errorType shouldBe "NOT_FOUND"
        result.output shouldBe "Google Workspace request refused: NOT_FOUND (HTTP 404)"
    }
    "the item budget of a list counts what is returned: more allowed files than maxItems fails the whole list" {
        val result = call("drive_list", """{"drive":{"enabled":true,"allowedSharedDriveIds":["sd"]},"maxItems":2}""", "{}") {
            response("{\"files\":[" + (1..3).joinToString(",") { i -> """{"id":"f$i","name":"File $i","mimeType":"text/plain","driveId":"sd"}""" } + "]}")
        }
        result.errorType shouldBe "LIMIT_EXCEEDED"
        result.output.contains("File") shouldBe false
    }
    "a service that is not enabled exposes no tool, whatever its section says" {
        listOf("{}", """{"gmail":{"enabled":false,"requiredLabelIds":[]}}""", """{"drive":{"allowMyDrive":true}}""").forEach { config ->
            provider { error("No network") }.provideTools(mapper.readTree(config), "GW", context).size shouldBe 0
        }
    }
    "only the enabled services have tools" {
        val names = provider { error("No network") }.provideTools(mapper.readTree(
            """{"drive":{"enabled":true,"allowedSharedDriveIds":["d"]},"calendar":{"enabled":true,"allowedCalendarIds":["team@example.test"]}}"""), "GW", context).map { it.name }
        names.size shouldBe 5
        names.none { it.contains("gmail") } shouldBe true
    }
    "an enabled service without anything to read is refused at the field that is missing" {
        listOf(
            """{"drive":{"enabled":true}}""" to "drive.allowedSharedDriveIds",
            """{"calendar":{"enabled":true}}""" to "calendar.allowedCalendarIds",
        ).forEach { (config, field) ->
            val refused = shouldThrow<GoogleConfigRefused> { provider { error("No network") }.provideTools(mapper.readTree(config), "GW", context) }
            refused.code shouldBe "INVALID_CONFIG"
            refused.field shouldBe field
        }
    }
    "save-time validation needs no host policy: without a context only the configuration is checked" {
        provider { error("No network") }.provideTools(mapper.readTree(myDrive), "GW", null).size shouldBe 3
    }
    "an enabled service the platform policy does not offer fails the load, naming the service" {
        val bound = context.copy(connectionCapability = FakeCapability(services = mapOf("DRIVE" to setOf(DRIVE_SCOPE))))
        val refused = shouldThrow<GoogleConfigRefused> {
            provider { error("No network") }.provideTools(mapper.readTree(calendarOf("team@example.test")), "GW", bound)
        }
        refused.code shouldBe "SERVICE_UNAVAILABLE"
        refused.field shouldBe "calendar.enabled"
    }
    "no platform policy, or no single origin, fails the load instead of falling back to built-in values" {
        listOf(context.copy(connectionCapability = null), context.copy(connectionCapability = FakeCapability(origins = emptySet())),
            context.copy(connectionCapability = FakeCapability(origins = setOf(ORIGIN, "https://other.example.test:443")))).forEach { bound ->
            shouldThrow<GoogleConfigRefused> {
                provider { error("No network") }.provideTools(mapper.readTree(myDrive), "GW", bound)
            }.code shouldBe "POLICY_MISSING"
        }
    }
    "the origin the transport talks to is the one the platform policy gives, per call" {
        val origins = mutableListOf<String>()
        val capability = FakeCapability()
        val bound = context.copy(connectionCapability = capability)
        val tool = GoogleWorkspaceToolProvider { origin -> origins.add(origin); GoogleTransport { _, _ -> response("""{"id":"f","ownedByMe":true,"mimeType":"text/plain"}""") } }
            .provideTools(mapper.readTree(myDrive), "GW", bound).single { it.name == "GW__drive_metadata" }
        tool.executeWithJson("""{"fileId":"f"}""", bound).success shouldBe true
        capability.origins = setOf("https://moved.example.test:443")
        tool.executeWithJson("""{"fileId":"f"}""", bound).success shouldBe true
        origins shouldBe listOf(ORIGIN, "https://moved.example.test:443")
    }
    "a service withdrawn by the platform policy after the tools were built is refused at the call" {
        val capability = FakeCapability()
        val bound = context.copy(connectionCapability = capability)
        var calls = 0
        val tool = GoogleWorkspaceToolProvider { _ -> GoogleTransport { _, _ -> calls++; response("{}") } }
            .provideTools(mapper.readTree(myDrive), "GW", bound).single { it.name == "GW__drive_metadata" }
        capability.services = emptyMap()
        tool.executeWithJson("""{"fileId":"f"}""", bound).errorType shouldBe "POLICY_DENIED"
        calls shouldBe 0
    }
    "the namespace description lists the enabled services only" {
        val p = provider { error("No network") }
        p.describeNamespace(mapper.readTree(myDrive), "GW", context)!!.startsWith("Google Workspace (Drive):") shouldBe true
        p.describeNamespace(mapper.readTree("{}"), "GW", context) shouldBe null
        p.describeNamespace(mapper.readTree("""{"drive":{"enabled":true,"allowMyDrive":true},"gmail":{"enabled":true,"requiredLabelIds":["L"]}}"""), "GW", context)!!
            .startsWith("Google Workspace (Drive, Gmail):") shouldBe true
    }

    // ---------------------------------------------------------------------------------------------------------
    // The OAuth grant is checked against what the host allows, on every call
    // ---------------------------------------------------------------------------------------------------------

    listOf("https://www.googleapis.com/auth/drive", "unknown", "", null, CALENDAR_SCOPE, "$DRIVE_SCOPE https://www.googleapis.com/auth/drive").forEach { scope ->
        "actual OAuth grant scope=$scope is refused before any resource request" {
            var calls = 0
            val bound = context.copy(credentialProvider = { credential(scope) })
            val result = GoogleWorkspaceToolProvider { _ -> GoogleTransport { _, _ -> calls++; response("""{"files":[]}""") } }
                .provideTools(mapper.readTree(myDrive), "GW", bound)
                .single { it.name == "GW__drive_list" }.executeWithJson("{}", bound)
            result.errorType shouldBe "AUTH_MISSING"
            calls shouldBe 0
        }
    }
    "a grant with a scope the platform policy no longer allows is refused" {
        var calls = 0
        val bound = context.copy(connectionCapability = FakeCapability(services = mapOf("DRIVE" to setOf(DRIVE_SCOPE))))
        val result = GoogleWorkspaceToolProvider { _ -> GoogleTransport { _, _ -> calls++; response("{}") } }
            .provideTools(mapper.readTree(myDrive), "GW", bound).single { it.name == "GW__drive_metadata" }
            .executeWithJson("""{"fileId":"f"}""", bound)
        result.errorType shouldBe "AUTH_MISSING"
        calls shouldBe 0
    }

    // ---------------------------------------------------------------------------------------------------------
    // Drive
    // ---------------------------------------------------------------------------------------------------------

    "drive list asks every allowed shared drive explicitly, and My Drive without the shared drives only when allowed" {
        val queries = mutableListOf<Map<String, String>>()
        val result = call("drive_list", """{"drive":{"enabled":true,"allowedSharedDriveIds":["a","b"],"allowMyDrive":true}}""", "{}") {
            it.path shouldBe "/drive/v3/files"
            queries.add(it.query)
            response("""{"files":[]}""")
        }
        result.success shouldBe true
        queries.map { it["corpora"] to it["driveId"] } shouldBe listOf("drive" to "a", "drive" to "b", "user" to null)
        queries.forEach { it["supportsAllDrives"] shouldBe "true" }
        queries.take(2).forEach { it["includeItemsFromAllDrives"] shouldBe "true" }
        queries.last()["includeItemsFromAllDrives"] shouldBe "false"
    }
    "drive list never asks for My Drive when it is not allowed, nor for a blocked shared drive" {
        val queries = mutableListOf<Map<String, String>>()
        call("drive_list", """{"drive":{"enabled":true,"allowedSharedDriveIds":["a"],"blockedSharedDriveIds":["b"]}}""", "{}") {
            queries.add(it.query)
            response("""{"files":[]}""")
        }.success shouldBe true
        queries.map { it["corpora"] to it["driveId"] } shouldBe listOf("drive" to "a")
    }
    "drive list returns the files of every allowed shared drive, merged" {
        val result = call("drive_list", """{"drive":{"enabled":true,"allowedSharedDriveIds":["a","b"]}}""", "{}") {
            val drive = it.query.getValue("driveId")
            response("""{"files":[{"id":"${drive}1","driveId":"$drive","name":"File of $drive","mimeType":"text/plain"}]}""")
        }
        result.success shouldBe true
        result.output.contains("File of a") shouldBe true
        result.output.contains("File of b") shouldBe true
    }
    "the item budget is shared by the queries of one list, and going over discards everything" {
        fun files(drive: String) = response("""{"files":[{"id":"${drive}1","driveId":"$drive","name":"Visible","mimeType":"text/plain"},{"id":"${drive}2","driveId":"$drive","name":"Visible","mimeType":"text/plain"}]}""")
        val items = call("drive_list", """{"drive":{"enabled":true,"allowedSharedDriveIds":["a","b"]},"maxItems":3}""", "{}") { files(it.query.getValue("driveId")) }
        items.errorType shouldBe "LIMIT_EXCEEDED"
        items.output.contains("Visible") shouldBe false
    }
    "the page budget applies to each drive asked: more drives than maxPages still list, a drive over it fails the list" {
        val drives = listOf("a", "b", "c")
        val config = """{"drive":{"enabled":true,"allowMyDrive":true,"allowedSharedDriveIds":["a","b","c"]},"maxPages":1}"""
        val asked = mutableListOf<String>()
        val listed = call("drive_list", config, "{}") {
            val drive = it.query["driveId"]
            asked.add(drive ?: "my-drive")
            if (drive == null) response("""{"files":[{"id":"m1","ownedByMe":true,"name":"Mine","mimeType":"text/plain"}]}""")
            else response("""{"files":[{"id":"${drive}1","driveId":"$drive","name":"File of $drive","mimeType":"text/plain"}]}""")
        }
        listed.success shouldBe true
        asked shouldBe drives + "my-drive"
        (drives.map { "File of $it" } + "Mine").forEach { listed.output.contains(it) shouldBe true }
        // One drive needs a second page: over its own budget, the whole list fails, nothing of the others escapes.
        val over = call("drive_list", config, "{}") {
            val drive = it.query["driveId"]
            if (drive == "b") response("""{"files":[{"id":"b1","driveId":"b","name":"Visible","mimeType":"text/plain"}],"nextPageToken":"next"}""")
            else response("""{"files":[]}""")
        }
        over.errorType shouldBe "LIMIT_EXCEEDED"
        over.output.contains("Visible") shouldBe false
    }
    "an answer containing the word Bearer is returned, an answer containing a secret of the credential is not" {
        val bound = context.copy(credentialProvider = {
            Credential(userId = user, authSettingId = UUID.randomUUID(), credentialType = CredentialType.OAUTH_TOKENS, data = mapOf(
                "accessToken" to "synthetic-token", "refreshToken" to "synthetic-refresh", "tokenType" to "Bearer",
                "scope" to allScopes, "expiresAt" to "2099-01-01T00:00:00Z"))
        })
        suspend fun metadata(name: String) = provider { response("""{"id":"f1","ownedByMe":true,"name":"$name","mimeType":"text/plain"}""") }
            .provideTools(mapper.readTree(myDrive), "GW", bound).single { it.name == "GW__drive_metadata" }
            .executeWithJson("""{"fileId":"f1"}""", bound)
        val ordinary = metadata("Bearer authentication guide")
        ordinary.success shouldBe true
        ordinary.output.contains("Bearer authentication guide") shouldBe true
        metadata("leak synthetic-refresh").errorType shouldBe "UPSTREAM_ERROR"
        metadata("leak synthetic-token").errorType shouldBe "UPSTREAM_ERROR"
    }
    "drive list filters denied metadata and hides raw totals and tokens" {
        val result = call("drive_list", sharedDrive(), "{}") {
            response("""{"files":[{"id":"good","driveId":"allowed","name":"Visible","mimeType":"text/plain"},{"id":"bad","driveId":"blocked","name":"SECRET","mimeType":"text/plain"}],"rawSecret":"SECRET"}""")
        }
        result.success shouldBe true
        result.output.contains("Visible") shouldBe true
        result.output.contains("SECRET") shouldBe false
    }
    "drive list fails closed if next page exceeds budget without returning first page" {
        val result = call("drive_list", """{"drive":{"enabled":true,"allowMyDrive":true},"maxPages":1}""", "{}") {
            response("""{"files":[{"id":"good","ownedByMe":true,"name":"Visible","mimeType":"text/plain"}],"nextPageToken":"SECRET_CURSOR"}""")
        }
        result.success shouldBe false
        result.errorType shouldBe "LIMIT_EXCEEDED"
        result.output.contains("Visible") shouldBe false
        result.output.contains("SECRET_CURSOR") shouldBe false
    }
    "drive shortcut to denied target is refused including shortcut metadata" {
        val result = call("drive_metadata", sharedDrive(), """{"fileId":"shortcut"}""") {
            when (it.path) {
                "/drive/v3/files/shortcut" -> response("""{"id":"shortcut","driveId":"allowed","name":"Secret shortcut","mimeType":"application/vnd.google-apps.shortcut","shortcutDetails":{"targetId":"target"}}""")
                else -> response("""{"id":"target","driveId":"denied","mimeType":"text/plain"}""")
            }
        }
        result.errorType shouldBe "POLICY_DENIED"
        result.output.contains("Secret shortcut") shouldBe false
    }
    "drive reads allowed text only after metadata recheck" {
        val paths = mutableListOf<GoogleRequest>()
        val result = call("drive_read", myDrive, """{"fileId":"good"}""") {
            paths.add(it)
            if (it.query["alt"] == "media") response("Hello", "text/plain")
            else response("""{"id":"good","ownedByMe":true,"mimeType":"text/plain"}""")
        }
        result.success shouldBe true
        result.output.contains("Hello") shouldBe true
        paths.size shouldBe 3
    }
    "a Google Doc is exported as Markdown by default, after the metadata recheck" {
        val result = call("drive_read", myDrive, """{"fileId":"good"}""") {
            if (it.path.endsWith("/export")) {
                it.query["mimeType"] shouldBe "text/markdown"
                it.content shouldBe true
                response("# Exported", "text/markdown")
            } else response("""{"id":"good","ownedByMe":true,"name":"Doc","mimeType":"application/vnd.google-apps.document"}""")
        }
        result.success shouldBe true
        result.output.contains("# Exported") shouldBe true
    }

    // ---------------------------------------------------------------------------------------------------------
    // Drive: any file type
    // ---------------------------------------------------------------------------------------------------------

    fun withDownloads(dir: java.nio.file.Path, extra: String = "") =
        """{"drive":{"enabled":true,"allowMyDrive":true,"downloadDirectory":"${dir.toString().replace("\\", "\\\\")}"$extra}}"""
    fun owned(mime: String, name: String = "File", id: String = "good") =
        response("""{"id":"$id","ownedByMe":true,"name":"$name","mimeType":"$mime"}""")

    listOf(
        Triple("application/vnd.google-apps.spreadsheet", "text/csv", "a,b\n1,2"),
        Triple("application/vnd.google-apps.presentation", "text/plain", "Slide one"),
    ).forEach { (mime, format, body) ->
        "a $mime is exported as $format and returned inline" {
            val result = call("drive_read", myDrive, """{"fileId":"good"}""") {
                if (it.path.endsWith("/export")) { it.query["mimeType"] shouldBe format; response(body, format) } else owned(mime)
            }
            result.success shouldBe true
            mapper.readTree(result.output).get("text").textValue() shouldBe body
        }
    }
    listOf("text/csv", "application/json", "text/markdown", "application/xml", "application/x-yaml", "text/x-python").forEach { mime ->
        "a $mime file is downloaded as it is and returned inline" {
            val result = call("drive_read", myDrive, """{"fileId":"good"}""") {
                if (it.query["alt"] == "media") response("content of $mime", mime) else owned(mime)
            }
            result.success shouldBe true
            mapper.readTree(result.output).get("text").textValue() shouldBe "content of $mime"
        }
    }
    "text is decoded with the charset Google names" {
        val result = call("drive_read", myDrive, """{"fileId":"good"}""") {
            if (it.query["alt"] == "media") GoogleResponse(200, "text/plain; charset=ISO-8859-1", "caf\u00e9".toByteArray(Charsets.ISO_8859_1))
            else owned("text/plain")
        }
        mapper.readTree(result.output).get("text").textValue() shouldBe "caf\u00e9"
    }
    "a requested export format is used when Google offers it for the type, and refused otherwise" {
        val dir = kotlin.io.path.createTempDirectory("gw")
        val result = call("drive_read", withDownloads(dir), """{"fileId":"good","format":"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"}""") {
            if (it.path.endsWith("/export")) GoogleResponse(200, it.query.getValue("mimeType"), byteArrayOf(0x50, 0x4B, 0x03, 0x04))
            else owned("application/vnd.google-apps.spreadsheet", "Budget")
        }
        result.success shouldBe true
        mapper.readTree(result.output).get("savedTo").textValue() shouldBe "google-drive/good-Budget.xlsx"
        var exports = 0
        val refused = call("drive_read", myDrive, """{"fileId":"good","format":"image/png"}""") {
            if (it.path.endsWith("/export")) { exports++; response("x") } else owned("application/vnd.google-apps.document")
        }
        refused.errorType shouldBe "INVALID_INPUT"
        refused.output.contains("text/markdown") shouldBe true
        exports shouldBe 0
    }
    "a Sheet is exported as xlsx, every tab, when there is a folder to save it in" {
        val dir = kotlin.io.path.createTempDirectory("gw")
        val result = call("drive_read", withDownloads(dir), """{"fileId":"good"}""") {
            if (it.path.endsWith("/export")) {
                it.query["mimeType"] shouldBe GoogleContent.XLSX
                GoogleResponse(200, GoogleContent.XLSX, byteArrayOf(0x50, 0x4B, 0x03, 0x04))
            } else owned(GoogleContent.SPREADSHEET, "Plan")
        }
        result.success shouldBe true
        mapper.readTree(result.output).get("savedTo").textValue() shouldBe "google-drive/good-Plan.xlsx"
    }
    "a keyword is searched in the name and in the content" {
        val queries = mutableListOf<String>()
        call("drive_list", sharedDrive(), """{"query":"budget"}""") { queries.add(it.query.getValue("q")); response("""{"files":[]}""") }.success shouldBe true
        queries.single() shouldBe "trashed = false and (name contains 'budget' or fullText contains 'budget')"
    }
    "a binary file is saved to the google-drive folder of the case exchange, under a safe name" {
        val dir = kotlin.io.path.createTempDirectory("gw")
        val pdf = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x00, 0xFF.toByte())
        val result = call("drive_read", withDownloads(dir), """{"fileId":"good"}""") {
            if (it.query["alt"] == "media") GoogleResponse(200, "application/pdf", pdf) else owned("application/pdf", "../../Q3 report: final.pdf")
        }
        result.success shouldBe true
        val saved = mapper.readTree(result.output).get("savedTo").textValue()
        saved shouldBe "google-drive/good-_.._Q3 report_ final.pdf"
        java.nio.file.Files.readAllBytes(dir.resolve(saved)).toList() shouldBe pdf.toList()
        java.nio.file.Files.list(dir.resolve("google-drive")).use { it.count() } shouldBe 1
        java.nio.file.Files.list(dir).use { entries -> entries.map { it.fileName.toString() }.toList() } shouldBe listOf("google-drive")
    }
    "names that try to leave the folder never do" {
        listOf("..", "a/b", "/etc/passwd", "x".repeat(400), "", "...hidden").forEach { name ->
            val fileName = GoogleContent.fileName("id1", name, ".pdf")
            fileName.contains('/') shouldBe false
            fileName.startsWith("id1-") shouldBe true
            (fileName.length <= 4 + 100 + 4) shouldBe true
            val dir = java.nio.file.Path.of("/tmp/case/google-drive")
            dir.resolve(fileName).normalize().parent shouldBe dir
        }
    }
    "a binary file without a download folder is refused with the setting to change, and its content is never fetched" {
        var contentCalls = 0
        val result = call("drive_read", myDrive, """{"fileId":"good"}""") {
            if (it.query["alt"] == "media") { contentCalls++; GoogleResponse(200, "application/pdf", byteArrayOf(1, 2)) } else owned("application/pdf")
        }
        result.errorType shouldBe "UNSUPPORTED"
        result.output.contains("drive.downloadDirectory") shouldBe true
        contentCalls shouldBe 0
    }
    "long text is truncated with a marker without a download folder, and saved whole with one" {
        val long = "line\n".repeat(10_000)
        val truncated = call("drive_read", myDrive, """{"fileId":"good"}""") {
            if (it.query["alt"] == "media") response(long, "text/plain") else owned("text/plain")
        }
        truncated.success shouldBe true
        (truncated.output.length <= 16384) shouldBe true
        val node = mapper.readTree(truncated.output)
        node.get("truncated").booleanValue() shouldBe true
        node.get("text").textValue().contains("[truncated: showing") shouldBe true
        val dir = kotlin.io.path.createTempDirectory("gw")
        val saved = call("drive_read", withDownloads(dir), """{"fileId":"good"}""") {
            if (it.query["alt"] == "media") response(long, "text/plain") else owned("text/plain", "notes.txt")
        }
        saved.success shouldBe true
        java.nio.file.Files.readString(dir.resolve(mapper.readTree(saved.output).get("savedTo").textValue())) shouldBe long
    }
    "a file larger than maxDownloadBytes is refused, and the cap is what the content request carries" {
        val caps = mutableListOf<Long>()
        call("drive_read", """{"drive":{"enabled":true,"allowMyDrive":true,"maxDownloadBytes":2097152}}""", """{"fileId":"good"}""") {
            if (it.content) { caps.add(it.maxBytes); throw Refusal("LIMIT_EXCEEDED") } else owned("text/plain")
        }.errorType shouldBe "LIMIT_EXCEEDED"
        caps shouldBe listOf(2097152L)
    }
    "a file moved out of the allowed drives while it is read is neither returned nor written" {
        val dir = kotlin.io.path.createTempDirectory("gw")
        var metadataCalls = 0
        val result = call("drive_read", """{"drive":{"enabled":true,"allowedSharedDriveIds":["allowed"],"downloadDirectory":"$dir"}}""", """{"fileId":"good"}""") {
            if (it.query["alt"] == "media") GoogleResponse(200, "application/pdf", byteArrayOf(1, 2, 3))
            else { metadataCalls++; response("""{"id":"good","driveId":"${if (metadataCalls == 1) "allowed" else "denied"}","name":"SECRET","mimeType":"application/pdf"}""") }
        }
        result.errorType shouldBe "POLICY_DENIED"
        java.nio.file.Files.exists(dir.resolve("google-drive")) shouldBe false
    }
    "a shortcut is read as its target once the target passes the policy, and refused when it does not" {
        val shortcut = """{"id":"link","driveId":"allowed","name":"Link","mimeType":"application/vnd.google-apps.shortcut","shortcutDetails":{"targetId":"target"}}"""
        val read = call("drive_read", sharedDrive(), """{"fileId":"link"}""") {
            when {
                it.query["alt"] == "media" -> { it.path shouldBe "/drive/v3/files/target"; response("target text", "text/plain") }
                it.path.endsWith("/link") -> response(shortcut)
                else -> response("""{"id":"target","driveId":"allowed","name":"Target","mimeType":"text/plain"}""")
            }
        }
        read.success shouldBe true
        mapper.readTree(read.output).get("text").textValue() shouldBe "target text"
        call("drive_read", sharedDrive(), """{"fileId":"link"}""") {
            if (it.path.endsWith("/link")) response(shortcut) else response("""{"id":"target","driveId":"denied","mimeType":"text/plain"}""")
        }.errorType shouldBe "POLICY_DENIED"
    }
    "Google types that cannot be exported, and folders, are refused with a reason" {
        listOf("application/vnd.google-apps.form", "application/vnd.google-apps.folder").forEach { mime ->
            val result = call("drive_read", myDrive, """{"fileId":"good"}""") { owned(mime) }
            result.errorType shouldBe "UNSUPPORTED"
            result.output.contains("(") shouldBe true
        }
    }
    "drive list filters by content, type and folder, and checks the folder before any query" {
        val queries = mutableListOf<Map<String, String>>()
        val listed = call("drive_list", sharedDrive(), """{"fullText":"it's","mimeType":"application/pdf","folderId":"folder"}""") {
            if (it.path == "/drive/v3/files/folder") response("""{"id":"folder","driveId":"allowed","mimeType":"application/vnd.google-apps.folder"}""")
            else {
                queries.add(it.query)
                response("""{"files":[{"id":"f","driveId":"allowed","name":"Report","mimeType":"application/pdf","size":"1234","modifiedTime":"2026-11-27T10:00:00Z","webViewLink":"https://drive.google.com/file/d/f/view","parents":["SECRET"]}]}""")
            }
        }
        listed.success shouldBe true
        queries.single()["q"] shouldBe "trashed = false and fullText contains 'it\\'s' and mimeType = 'application/pdf' and 'folder' in parents"
        queries.single()["driveId"] shouldBe "allowed"
        val file = mapper.readTree(listed.output).get("files").single()
        file.get("size").textValue() shouldBe "1234"
        file.get("webViewLink").textValue() shouldBe "https://drive.google.com/file/d/f/view"
        listed.output.contains("SECRET") shouldBe false
        var lists = 0
        call("drive_list", sharedDrive(), """{"folderId":"folder"}""") {
            if (it.path == "/drive/v3/files/folder") response("""{"id":"folder","driveId":"denied","mimeType":"application/vnd.google-apps.folder"}""")
            else { lists++; response("""{"files":[]}""") }
        }.errorType shouldBe "POLICY_DENIED"
        lists shouldBe 0
        call("drive_list", sharedDrive(), """{"mimeType":"x' or '1'='1"}""") { lists++; response("""{"files":[]}""") }.errorType shouldBe "INVALID_INPUT"
        lists shouldBe 0
    }
    "a saved download folder must be the case exchange token, so no fixed path and no namespace exchange" {
        provider { error("No network") }.provideTools(mapper.readTree("""{"drive":{"enabled":true,"allowMyDrive":true,"downloadDirectory":"{{CASE_EXCHANGE}}"}}"""), "GW", null).size shouldBe 3
        provider { error("No network") }.provideTools(mapper.readTree("""{"drive":{"enabled":true,"allowMyDrive":true,"downloadDirectory":""}}"""), "GW", null).size shouldBe 3
        listOf("{{NAMESPACE_EXCHANGE}}", "/tmp/anywhere", "{{CASE_EXCHANGE}}/../x", "relative").forEach { dir ->
            shouldThrow<GoogleConfigRefused> {
                provider { error("No network") }.provideTools(mapper.readTree("""{"drive":{"enabled":true,"allowMyDrive":true,"downloadDirectory":"$dir"}}"""), "GW", null)
            }.field shouldBe "drive.downloadDirectory"
        }
        // At run time an unresolved token never becomes a path: the service drops the integration, and a token left
        // in place by mistake is refused here too.
        shouldThrow<GoogleConfigRefused> {
            provider { error("No network") }.provideTools(mapper.readTree("""{"drive":{"enabled":true,"allowMyDrive":true,"downloadDirectory":"{{NAMESPACE_EXCHANGE}}"}}"""), "GW", context)
        }.field shouldBe "drive.downloadDirectory"
    }
    "the read tool tells the agent where long and binary files go only when a folder is configured" {
        fun description(config: String) = provider { error("No network") }.provideTools(mapper.readTree(config), "GW", context).single { it.name == "GW__drive_read" }.description
        description(withDownloads(java.nio.file.Path.of("/tmp/case"))).contains("savedTo") shouldBe true
        description(myDrive).contains("cannot be read") shouldBe true
    }
    "drive incomplete search discards even governed results" {
        val result = call("drive_list", myDrive, "{}") {
            response("""{"files":[],"incompleteSearch":true}""")
        }
        result.errorType shouldBe "UPSTREAM_ERROR"
    }
    "default deny refuses My Drive not owned by credential user" {
        call("drive_metadata", sharedDrive("x"), """{"fileId":"shared"}""") { response("""{"id":"shared","mimeType":"text/plain","ownedByMe":false}""") }.errorType shouldBe "POLICY_DENIED"
        call("drive_metadata", myDrive, """{"fileId":"shared"}""") { response("""{"id":"shared","mimeType":"text/plain","ownedByMe":false}""") }.errorType shouldBe "POLICY_DENIED"
    }

    // ---------------------------------------------------------------------------------------------------------
    // Calendar
    // ---------------------------------------------------------------------------------------------------------

    "calendar reads a bounded event list from explicitly allowed calendar only" {
        val result = call("calendar_events", calendarOf("team@example.test"),
            """{"calendarId":"team@example.test","timeMin":"2026-01-01T00:00:00Z","timeMax":"2026-01-03T00:00:00Z"}""") {
            response("""{"items":[{"id":"evt","summary":"Meeting","start":{"dateTime":"2026-01-01T10:00:00Z"},"end":{"dateTime":"2026-01-01T11:00:00Z"},"attendees":[{"email":"SECRET"}]}],"summary":"SECRET"}""")
        }
        result.success shouldBe true
        result.output.contains("Meeting") shouldBe true
        result.output.contains("SECRET") shouldBe false
    }
    listOf(
        "2026-02-01T00:00:00Z" to true,
        "2026-02-01T00:00:00.000000001Z" to false,
        "2026-02-01T01:00:00+01:00" to true,
        "2026-02-01T01:00:00.000000001+01:00" to false,
    ).forEach { (end, accepted) ->
        "calendar exact 31-day boundary end=$end accepted=$accepted" {
            var calls = 0
            val result = call("calendar_events", calendarOf("allowed"),
                """{"calendarId":"allowed","timeMin":"2026-01-01T00:00:00Z","timeMax":"$end"}""") {
                calls++; response("""{"items":[]}""")
            }
            result.success shouldBe accepted
            if (!accepted) result.errorType shouldBe "INVALID_INPUT"
            calls shouldBe if (accepted) 1 else 0
        }
    }
    "calendar denies an accessible unlisted calendar without network" {
        var calls = 0
        val result = call("calendar_event", calendarOf("allowed"), """{"calendarId":"denied","eventId":"evt"}""") {
            calls++; response("""{"id":"evt","summary":"SECRET"}""")
        }
        result.errorType shouldBe "POLICY_DENIED"
        calls shouldBe 0
    }
    "calendar refuses mismatched returned event ID" {
        val result = call("calendar_event", calendarOf("allowed"), """{"calendarId":"allowed","eventId":"evt"}""") {
            response("""{"id":"other","summary":"SECRET"}""")
        }
        result.errorType shouldBe "UPSTREAM_ERROR"
    }
    "allowing my calendar alone enables the calendar tools, and nothing else" {
        val names = provider { error("No network") }.provideTools(mapper.readTree("""{"calendar":{"enabled":true,"allowMyCalendar":true}}"""), "GW", context).map { it.name }
        names.sorted() shouldBe listOf("GW__calendar_event", "GW__calendar_events")
    }
    "my calendar is the primary calendar of the connected account, and no other calendar comes with it" {
        val paths = mutableListOf<String>()
        val config = """{"calendar":{"enabled":true,"allowMyCalendar":true}}"""
        call("calendar_events", config, """{"calendarId":"primary","timeMin":"2026-01-01T00:00:00Z","timeMax":"2026-01-03T00:00:00Z"}""") {
            paths.add(it.path); response("""{"items":[]}""")
        }.success shouldBe true
        call("calendar_event", config, """{"calendarId":"primary","eventId":"evt"}""") {
            paths.add(it.path); response("""{"id":"evt","summary":"Mine"}""")
        }.output.contains("Mine") shouldBe true
        paths shouldBe listOf("/calendar/v3/calendars/primary/events", "/calendar/v3/calendars/primary/events/evt")
        var calls = 0
        call("calendar_event", config, """{"calendarId":"other@example.test","eventId":"evt"}""") { calls++; response("{}") }.errorType shouldBe "POLICY_DENIED"
        calls shouldBe 0
    }
    "primary is refused when my calendar is not allowed, even if other calendars are listed" {
        var calls = 0
        val result = call("calendar_event", calendarOf("allowed"), """{"calendarId":"primary","eventId":"evt"}""") { calls++; response("{}") }
        result.errorType shouldBe "INVALID_INPUT"
        calls shouldBe 0
    }
    "my calendar and listed calendars combine, each on its own" {
        val config = """{"calendar":{"enabled":true,"allowMyCalendar":true,"allowedCalendarIds":["team@example.test"]}}"""
        listOf("primary", "team@example.test").forEach { id ->
            call("calendar_event", config, """{"calendarId":"$id","eventId":"evt"}""") { response("""{"id":"evt","summary":"Meeting"}""") }.success shouldBe true
        }
    }
    "the calendar tool description tells the agent how to name its own calendar only when it may" {
        fun descriptionOf(config: String) = provider { error("No network") }.provideTools(mapper.readTree(config), "GW", context).first { it.name == "GW__calendar_events" }.description
        descriptionOf("""{"calendar":{"enabled":true,"allowMyCalendar":true}}""").contains("'primary'") shouldBe true
        descriptionOf(calendarOf("team@example.test")).contains("primary") shouldBe false
    }
    "calendar invalid date window is a bounded input refusal" {
        call("calendar_events", calendarOf("allowed"), """{"calendarId":"allowed","timeMin":"2026-01-01T00:00:00Z","timeMax":"2026-12-01T00:00:00Z"}""") { error("No network") }.errorType shouldBe "INVALID_INPUT"
    }

    // ---------------------------------------------------------------------------------------------------------
    // Gmail: the required labels are the only grant (stopgap)
    // ---------------------------------------------------------------------------------------------------------

    "gmail search narrows by label, then rechecks the live labels of every candidate" {
        val listQueries = mutableListOf<Map<String, String>>()
        val result = call("gmail_search", gmailOf("Label_1"), """{"query":"hello"}""") {
            when (it.path) {
                "/gmail/v1/users/me/messages" -> { listQueries.add(it.query); response("""{"messages":[{"id":"good","threadId":"hidden"},{"id":"bad","threadId":"SECRET"}],"resultSizeEstimate":999}""") }
                "/gmail/v1/users/me/messages/good" -> response("""{"id":"good","labelIds":["Label_1"],"snippet":"SECRET","payload":{"headers":[{"name":"Subject","value":"Visible"}]}}""")
                else -> response("""{"id":"bad","labelIds":["INBOX"],"snippet":"SECRET","payload":{"headers":[{"name":"Subject","value":"SECRET"}]}}""")
            }
        }
        result.success shouldBe true
        result.output.contains("Visible") shouldBe true
        result.output.contains("SECRET") shouldBe false
        listQueries.single()["labelIds"] shouldBe "Label_1"
        listQueries.single()["q"] shouldBe "hello"
    }
    "gmail reads a message only when it carries all the required labels" {
        val result = call("gmail_metadata", gmailOf("Label_1", "Label_2"), """{"messageId":"good"}""") {
            response("""{"id":"good","labelIds":["INBOX","Label_1"],"payload":{"headers":[]}}""")
        }
        result.errorType shouldBe "POLICY_DENIED"
        call("gmail_metadata", gmailOf("Label_1", "Label_2"), """{"messageId":"good"}""") {
            response("""{"id":"good","labelIds":["Label_2","Label_1"],"payload":{"headers":[{"name":"Subject","value":"Hi"}]}}""")
        }.success shouldBe true
    }
    "gmail never asks which account is connected: there is no mailbox check any more" {
        val paths = mutableListOf<String>()
        call("gmail_metadata", gmailOf("Label_1"), """{"messageId":"good"}""") {
            paths.add(it.path)
            response("""{"id":"good","labelIds":["Label_1"],"payload":{"headers":[]}}""")
        }.success shouldBe true
        paths shouldBe listOf("/gmail/v1/users/me/messages/good")
    }
    "gmail without required labels reads the whole mailbox, and searches it without a label filter" {
        val config = """{"gmail":{"enabled":true}}"""
        provider { error("No network") }.provideTools(mapper.readTree(config), "GW", null).size shouldBe 5
        provider { error("No network") }.provideTools(mapper.readTree("""{"gmail":{"enabled":true,"requiredLabelIds":null}}"""), "GW", null).size shouldBe 5
        val queries = mutableListOf<Map<String, String>>()
        val result = call("gmail_search", config, """{"query":"invoice"}""") {
            when (it.path) {
                "/gmail/v1/users/me/messages" -> { queries.add(it.query); response("""{"messages":[{"id":"m1"}]}""") }
                else -> response("""{"id":"m1","labelIds":["INBOX"],"payload":{"headers":[{"name":"Subject","value":"Invoice"}]}}""")
            }
        }
        result.success shouldBe true
        result.output.contains("Invoice") shouldBe true
        queries.single().containsKey("labelIds") shouldBe false
        queries.single()["q"] shouldBe "invoice"
        call("gmail_metadata", config, """{"messageId":"m2"}""") {
            response("""{"id":"m2","labelIds":[],"payload":{"headers":[{"name":"Subject","value":"Hi"}]}}""")
        }.success shouldBe true
    }
    "gmail reads only inline plain text of a labelled message and rechecks it" {
        val result = call("gmail_read", gmailOf("Label_1"), """{"messageId":"good"}""") {
            response("""{"id":"good","labelIds":["Label_1"],"payload":{"mimeType":"text/plain","body":{"data":"SGVsbG8"},"headers":[{"name":"Subject","value":"Greeting"}]}}""")
        }
        result.success shouldBe true
        result.output.contains("Hello") shouldBe true
    }
    "gmail selected HTML and attachment reads are refused" {
        listOf("""{"mimeType":"text/html","body":{"data":"SGVsbG8"}}""", """{"mimeType":"text/plain","body":{"attachmentId":"SECRET"}}""").forEach { payload ->
            val result = call("gmail_read", gmailOf("Label_1"), """{"messageId":"good"}""") {
                response("""{"id":"good","labelIds":["Label_1"],"payload":$payload}""")
            }
            result.errorType shouldBe "UNSUPPORTED"
            result.output.contains("SECRET") shouldBe false
        }
    }
    "gmail pagination exhaustion never returns partial results" {
        val result = call("gmail_search", """{"gmail":{"enabled":true,"requiredLabelIds":["Label_1"]},"maxPages":1}""", "{}") {
            response("""{"messages":[{"id":"good"}],"nextPageToken":"SECRET"}""")
        }
        result.errorType shouldBe "LIMIT_EXCEEDED"
        result.output.contains("SECRET") shouldBe false
    }
    "gmail selected metadata lookup failure discards earlier selected messages" {
        val result = call("gmail_search", gmailOf("Label_1"), "{}") {
            when (it.path) {
                "/gmail/v1/users/me/messages" -> response("""{"messages":[{"id":"good"},{"id":"bad"}]}""")
                "/gmail/v1/users/me/messages/good" -> response("""{"id":"good","labelIds":["Label_1"],"payload":{"headers":[{"name":"Subject","value":"SECRET"}]}}""")
                else -> GoogleResponse(500, "application/json", "SECRET")
            }
        }
        result.errorType shouldBe "UPSTREAM_ERROR"
        result.output.contains("SECRET") shouldBe false
    }

    // ---------------------------------------------------------------------------------------------------------
    // Configuration refusals
    // ---------------------------------------------------------------------------------------------------------

    "the gmail tool descriptions point the agent to sent mails and drafts" {
        val tools = provider { error("No network") }.provideTools(mapper.readTree("""{"gmail":{"enabled":true}}"""), "GW", null)
        fun description(suffix: String) = tools.single { it.name == "GW__$suffix" }.description
        description("gmail_search").contains("in:sent") shouldBe true
        description("gmail_search").contains("gmail_draft_list") shouldBe true
        description("gmail_draft_list").contains("gmail_draft_read") shouldBe true
        description("gmail_draft_read").contains("neither changed nor sent") shouldBe true
    }
    "gmail drafts are read on the REST drafts routes, by draft ID" {
        val paths = mutableListOf<String>()
        val result = call("gmail_draft_read", """{"gmail":{"enabled":true}}""", """{"draftId":"r1"}""") {
            paths.add(it.path)
            it.method shouldBe GoogleMethod.GET
            response("""{"id":"r1","message":{"id":"msg1","labelIds":["DRAFT"],"payload":{"mimeType":"text/plain","body":{"data":"SGVsbG8"},"headers":[{"name":"Subject","value":"Draft"}]}}}""")
        }
        result.success shouldBe true
        result.output.contains("Hello") shouldBe true
        result.output.contains("msg1") shouldBe false
        paths shouldBe listOf("/gmail/v1/users/me/drafts/r1", "/gmail/v1/users/me/drafts/r1")
    }

    // ---------------------------------------------------------------------------------------------------------
    // Configuration refusals
    // ---------------------------------------------------------------------------------------------------------

    "policy snapshot cannot be widened by mutating original configuration" {
        val config = mapper.readTree(sharedDrive())
        val tools = provider { response("""{"id":"bad","driveId":"denied","mimeType":"text/plain","name":"SECRET"}""") }.provideTools(config, "GW", context)
        (config.get("drive").get("allowedSharedDriveIds") as com.fasterxml.jackson.databind.node.ArrayNode).add("denied")
        tools.single { it.name == "GW__drive_metadata" }.executeWithJson("""{"fileId":"bad"}""", context).errorType shouldBe "POLICY_DENIED"
    }
    listOf(
        Triple("null", "INVALID_CONFIG", "parameters"),
        Triple("[]", "INVALID_CONFIG", "parameters"),
        Triple("""{"drive":{"allowMyDrive":"true"}}""", "INVALID_CONFIG", "drive.allowMyDrive"),
        Triple("""{"drive":{"enabled":"yes"}}""", "INVALID_CONFIG", "drive.enabled"),
        Triple("""{"gmail":{"enabled":1}}""", "INVALID_CONFIG", "gmail.enabled"),
        Triple("""{"maxPages":0}""", "INVALID_CONFIG", "maxPages"),
        Triple("""{"maxItems":1.0}""", "INVALID_CONFIG", "maxItems"),
        Triple("""{"drive":{"enabled":true,"allowedSharedDriveIds":["a"],"blockedSharedDriveIds":["a"]}}""", "INVALID_CONFIG", "drive.blockedSharedDriveIds"),
        Triple("""{"gmail":{"mailbox":"user@example.test"}}""", "INVALID_CONFIG", "gmail"),
        Triple("""{"gmail":{"allowedMessageIds":["msg"]}}""", "INVALID_CONFIG", "gmail"),
        Triple("""{"baseUrl":"https://evil.test"}""", "INVALID_CONFIG", "parameters"),
        Triple("""{"tokenUrl":"https://evil.test/token"}""", "INVALID_CONFIG", "parameters"),
        Triple("""{"scopes":["https://evil.test/scope"]}""", "INVALID_CONFIG", "parameters"),
        Triple("""{"allowMutations":true}""", "INVALID_CONFIG", "parameters"),
        Triple("""{"drive":{"evilKey":true}}""", "INVALID_CONFIG", "drive"),
        Triple("""{"calendar":{"allowedCalendarIds":["team@example.test","primary"]}}""", "INVALID_INPUT", "calendar.allowedCalendarIds[1]"),
        Triple("""{"drive":{"allowedSharedDriveIds":["a/b"]}}""", "INVALID_INPUT", "drive.allowedSharedDriveIds[0]"),
        Triple("""{"gmail":{"enabled":true,"requiredLabelIds":["Mon libellé"]}}""", "INVALID_INPUT", "gmail.requiredLabelIds[0]"),
    ).forEach { (config, code, field) ->
        "invalid configuration $config is refused as $code at $field, without leaking any value" {
            val refused = shouldThrow<GoogleConfigRefused> {
                provider { error("No network") }.provideTools(mapper.readTree(config), "GW", context)
            }
            refused.code shouldBe code
            refused.field shouldBe field
            refused.cause shouldBe null
            refused.message!!.startsWith("Google Workspace configuration refused: $code at $field: ") shouldBe true
            refused.reason.isNullOrBlank() shouldBe false
            // "primary" is not checked: the constant reason of a bare-ID refusal names the refused aliases.
            listOf("evil", "a/b", "libellé", "team@", "user@example").forEach { secret -> refused.message!!.contains(secret) shouldBe false }
        }
    }
    "an ID both allowed and blocked is refused with a reason an administrator can act on" {
        val refused = shouldThrow<GoogleConfigRefused> {
            provider { error("No network") }.provideTools(
                mapper.readTree("""{"drive":{"enabled":true,"allowedSharedDriveIds":["secretDrive"],"blockedSharedDriveIds":["secretDrive"]}}"""), "GW", context)
        }
        refused.message shouldBe "Google Workspace configuration refused: INVALID_CONFIG at drive.blockedSharedDriveIds: " +
            "a shared drive ID cannot be both allowed and blocked"
        refused.message!!.contains("secretDrive") shouldBe false
    }
    "missing configuration and invalid configuration names are refused loudly" {
        shouldThrow<GoogleConfigRefused> {
            provider { error("No network") }.provideTools(null, "GW", context)
        }.field shouldBe "parameters"
        listOf(null, "", "A__B", "bad name", "x".repeat(37)).forEach { name ->
            val refused = shouldThrow<GoogleConfigRefused> {
                provider { error("No network") }.provideTools(mapper.readTree("{}"), name, context)
            }
            refused.code shouldBe "INVALID_CONFIG"
            refused.field shouldBe "name"
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Execution guards
    // ---------------------------------------------------------------------------------------------------------

    "malformed input and attempted write method are refused without transport" {
        var calls = 0
        val tools = GoogleWorkspaceToolProvider { _ -> GoogleTransport { _, _ -> calls++; response("{}") } }.provideTools(mapper.readTree(myDrive), "GW", context)
        val tool = tools.single { it.name == "GW__drive_metadata" }
        listOf("[]", "broken", """{"fileId":"../secret"}""", """{"fileId":"good","method":"DELETE"}""").forEach {
            tool.executeWithJson(it, context).success shouldBe false
        }
        calls shouldBe 0
        tools.size shouldBe 3
    }
    "binding rejects cross user and cross namespace execution and credentials" {
        var calls = 0
        val tools = GoogleWorkspaceToolProvider { _ -> GoogleTransport { _, _ -> calls++; response("{}") } }.provideTools(mapper.readTree(myDrive), "GW", context)
        val tool = tools.single { it.name == "GW__drive_metadata" }
        tool.executeWithJson("""{"fileId":"good"}""", context.copy(userId = UUID.randomUUID())).errorType shouldBe "AUTH_MISSING"
        tool.executeWithJson("""{"fileId":"good"}""", context.copy(namespaceId = UUID.randomUUID())).errorType shouldBe "AUTH_MISSING"
        calls shouldBe 0
    }
    "raw errors transport exceptions and credential echoes never escape" {
        val args = """{"fileId":"good"}"""
        listOf(302, 401, 403, 429, 500).forEach { code ->
            val result = call("drive_metadata", myDrive, args) { GoogleResponse(code, "application/json", "SECRET synthetic-token") }
            result.success shouldBe false
            result.output.contains("SECRET") shouldBe false
            result.output.contains("synthetic-token") shouldBe false
        }
        call("drive_metadata", myDrive, args) { throw IllegalStateException("SECRET synthetic-token") }.output.contains("SECRET") shouldBe false
        call("drive_metadata", myDrive, args) { response("""{"id":"good","ownedByMe":true,"mimeType":"text/plain","name":"synthetic-token"}""") }.success shouldBe false
    }
    "pagination loop or malformed later page discards prior results" {
        var calls = 0
        val result = call("drive_list", myDrive, "{}") {
            calls++
            response("""{"files":[{"id":"good","ownedByMe":true,"mimeType":"text/plain","name":"Visible"}],"nextPageToken":"loop"}""")
        }
        calls shouldBe 2
        result.errorType shouldBe "UPSTREAM_ERROR"
        result.output.contains("Visible") shouldBe false
    }
    "successful multi page drive list consumes cursor internally only" {
        var calls = 0
        val result = call("drive_list", myDrive, "{}") {
            calls++
            if (calls == 1) response("""{"files":[{"id":"good1","ownedByMe":true,"mimeType":"text/plain","name":"One"}],"nextPageToken":"PRIVATE_CURSOR"}""")
            else {
                it.query["pageToken"] shouldBe "PRIVATE_CURSOR"
                response("""{"files":[{"id":"good2","ownedByMe":true,"mimeType":"text/plain","name":"Two"}]}""")
            }
        }
        result.success shouldBe true
        result.output.contains("One") shouldBe true
        result.output.contains("Two") shouldBe true
        result.output.contains("PRIVATE_CURSOR") shouldBe false
    }
    "content move after read causes entire content to be discarded" {
        var metadataCalls = 0
        val result = call("drive_read", sharedDrive(), """{"fileId":"good"}""") {
            if (it.query["alt"] == "media") response("SECRET", "text/plain")
            else { metadataCalls++; response("""{"id":"good","driveId":"${if (metadataCalls == 1) "allowed" else "denied"}","mimeType":"text/plain"}""") }
        }
        result.errorType shouldBe "POLICY_DENIED"
        result.output.contains("SECRET") shouldBe false
    }
    "missing or cross user OAuth credentials refuse transport" {
        var calls = 0
        listOf(context.copy(userId = null), context.copy(credentialProvider = null), context.copy(credentialProvider = { null }),
            context.copy(credentialProvider = { credential(allScopes, owner = UUID.randomUUID()) })).forEach { binding ->
            val tool = GoogleWorkspaceToolProvider { _ -> GoogleTransport { _, _ -> calls++; response("{}") } }.provideTools(mapper.readTree(myDrive), "GW", binding).single { it.name == "GW__drive_metadata" }
            tool.executeWithJson("""{"fileId":"good"}""", binding).errorType shouldBe "AUTH_MISSING"
        }
        calls shouldBe 0
    }
    "allowed shortcut metadata does not expose target ID and target errors discard list" {
        val result = call("drive_metadata", sharedDrive(), """{"fileId":"shortcut"}""") {
            if (it.path.endsWith("shortcut")) response("""{"id":"shortcut","driveId":"allowed","name":"Visible","mimeType":"application/vnd.google-apps.shortcut","shortcutDetails":{"targetId":"target"}}""")
            else response("""{"id":"target","driveId":"allowed","mimeType":"text/plain"}""")
        }
        result.success shouldBe true
        result.output.contains("target") shouldBe false
    }
    "malformed later Drive page discards already checked entries" {
        var count = 0
        val result = call("drive_list", myDrive, "{}") {
            count++
            if (count == 1) response("""{"files":[{"id":"good","ownedByMe":true,"mimeType":"text/plain","name":"SECRET"}],"nextPageToken":"next"}""")
            else response("""{"files":[{"id":"bad","name":"SECRET"}]}""")
        }
        result.errorType shouldBe "UPSTREAM_ERROR"
        result.output.contains("SECRET") shouldBe false
    }
    "shortcut target lookup failure discards whole list rather than treating partial check as denial" {
        val result = call("drive_list", sharedDrive(), "{}") {
            if (it.path == "/drive/v3/files") response("""{"files":[{"id":"good","driveId":"allowed","mimeType":"text/plain","name":"SECRET"},{"id":"shortcut","driveId":"allowed","mimeType":"application/vnd.google-apps.shortcut","shortcutDetails":{"targetId":"target"}}]}""")
            else GoogleResponse(500, "application/json", "SECRET")
        }
        result.errorType shouldBe "UPSTREAM_ERROR"
        result.output.contains("SECRET") shouldBe false
    }
    "direct get identity mismatch and missing drive facts refuse raw metadata" {
        val args = """{"fileId":"good"}"""
        call("drive_metadata", myDrive, args) { response("""{"id":"other","ownedByMe":true,"mimeType":"text/plain","name":"SECRET"}""") }.errorType shouldBe "UPSTREAM_ERROR"
        call("drive_metadata", myDrive, args) { response("""{"id":"good","name":"SECRET"}""") }.errorType shouldBe "UPSTREAM_ERROR"
    }
    "denies Google-accessible file in blocked shared drive before returning metadata" {
        val requests = mutableListOf<String>()
        val transport = GoogleTransport { request, _ ->
            requests.add(request.path)
            GoogleResponse(200, "application/json", """{"id":"file1","driveId":"blocked","name":"DO_NOT_LEAK","mimeType":"text/plain"}""")
        }
        val tools = GoogleWorkspaceToolProvider { _ -> transport }.provideTools(
            mapper.readTree("""{"drive":{"enabled":true,"allowedSharedDriveIds":["allowed"],"blockedSharedDriveIds":["blocked"]}}"""), "GW", context)
        val result = tools.single { it.name == "GW__drive_metadata" }.executeWithJson("""{"fileId":"file1"}""", context)
        result.success shouldBe false
        result.errorType shouldBe "POLICY_DENIED"
        result.output.contains("DO_NOT_LEAK") shouldBe false
        requests shouldBe listOf("/drive/v3/files/file1")
    }
})
