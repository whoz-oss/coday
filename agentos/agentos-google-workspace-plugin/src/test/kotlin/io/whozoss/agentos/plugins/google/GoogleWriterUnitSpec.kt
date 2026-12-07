package io.whozoss.agentos.plugins.google

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.credential.CredentialType
import io.whozoss.agentos.sdk.tool.ToolContext
import java.util.Base64
import java.util.UUID

// Test fixtures standing for the server connection policy: read services and the two write services.
private const val DRIVE = "https://www.googleapis.com/auth/drive.readonly"
private const val CALENDAR = "https://www.googleapis.com/auth/calendar.readonly"
private const val GMAIL = "https://www.googleapis.com/auth/gmail.readonly"
private const val COMPOSE = "https://www.googleapis.com/auth/gmail.compose"
private const val EVENTS = "https://www.googleapis.com/auth/calendar.events"

/** The write services: a draft is created, never sent; an event invites only the allowed domains. */
class GoogleWriterUnitSpec : StringSpec({
    val mapper = jacksonObjectMapper()
    val user = UUID.randomUUID()
    val writeServices = mapOf("GMAIL_DRAFTS" to setOf(COMPOSE), "CALENDAR_WRITE" to setOf(EVENTS))
    val readServices = mapOf("DRIVE" to setOf(DRIVE), "CALENDAR" to setOf(CALENDAR), "GMAIL" to setOf(GMAIL))
    fun context(services: Map<String, Set<String>> = writeServices, scope: String = "$COMPOSE $EVENTS") = ToolContext(
        UUID.randomUUID(), user, "user@example.test", emptyList(),
        credentialProvider = {
            Credential(userId = user, authSettingId = UUID.randomUUID(), credentialType = CredentialType.OAUTH_TOKENS,
                data = mapOf("accessToken" to "synthetic-token", "scope" to scope))
        },
        authSettingName = "GOOGLE_COMPOSE", connectionCapability = FakeCapability(services = services))
    fun response(body: String) = GoogleResponse(200, "application/json", body)
    val requests = mutableListOf<GoogleRequest>()
    fun provider(responder: (GoogleRequest) -> GoogleResponse) =
        GoogleWorkspaceToolProvider { _ -> GoogleTransport { request, _ -> requests.add(request); responder(request) } }
    suspend fun call(operation: String, config: String, args: String, bound: ToolContext = context(), responder: (GoogleRequest) -> GoogleResponse) =
        provider(responder).provideTools(mapper.readTree(config), "GW", bound).single { it.name == "GW__$operation" }.executeWithJson(args, bound)
    beforeTest { requests.clear() }

    val drafts = """{"gmailDrafts":{"enabled":true}}"""
    fun draftsFor(vararg domains: String) = """{"gmailDrafts":{"enabled":true,"connectedAccountDomains":[${domains.joinToString(",") { "\"$it\"" }}]}}"""
    fun events(extra: String = "") = """{"calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["whoz.com"]$extra}}"""
    val created = { request: GoogleRequest ->
        when {
            request.path == "/gmail/v1/users/me/drafts" -> response("""{"id":"r-123"}""")
            request.method == GoogleMethod.POST -> response("""{"id":"evt1","htmlLink":"https://calendar.google.com/event?eid=x","start":{"dateTime":"2026-05-04T10:00:00+02:00"},"end":{"dateTime":"2026-05-04T11:00:00+02:00"},"attendees":[{"email":"SECRET@whoz.com"}]}""")
            else -> error("unexpected ${request.path}")
        }
    }
    fun decodedDraft(): String {
        val post = requests.single { it.method == GoogleMethod.POST }
        val raw = mapper.readTree(post.jsonBody).get("message").get("raw").textValue()
        return String(Base64.getUrlDecoder().decode(raw), Charsets.US_ASCII)
    }

    // ---------------------------------------------------------------------------------------------------------
    // A read-only integration stays read-only
    // ---------------------------------------------------------------------------------------------------------

    "the write services are off by default and expose no tool" {
        provider { error("No network") }.provideTools(mapper.readTree("{}"), "GW", context()).size shouldBe 0
        provider { error("No network") }.provideTools(mapper.readTree("""{"gmailDrafts":null,"calendarWrite":{"enabled":false,"allowedAttendeeDomains":null}}"""), "GW", context()).size shouldBe 0
    }
    "a write service the policy does not offer to the bound Auth Setting fails the load, naming its section" {
        // What a read-only Auth Setting gets: the host offers only the services whose scopes it requests.
        val readOnly = context(services = readServices, scope = "$DRIVE $CALENDAR $GMAIL")
        listOf(drafts to "gmailDrafts.enabled", events() to "calendarWrite.enabled").forEach { (config, field) ->
            val refused = shouldThrow<GoogleConfigRefused> { provider { error("No network") }.provideTools(mapper.readTree(config), "GW", readOnly) }
            refused.code shouldBe "SERVICE_UNAVAILABLE"
            refused.field shouldBe field
        }
    }
    "a grant without the compose scope cannot create a draft, and nothing is sent" {
        call("gmail_draft_create", drafts, """{"to":"a@whoz.com","subject":"Hi","body":"Hello"}""", context(scope = EVENTS), created).errorType shouldBe "AUTH_MISSING"
        requests.size shouldBe 0
    }
    "a read tool is never handed a write scope: a grant broader than the read services is refused" {
        val bound = context(services = readServices, scope = "$DRIVE $COMPOSE")
        val tool = provider { error("No network") }.provideTools(mapper.readTree("""{"drive":{"enabled":true,"allowMyDrive":true}}"""), "GW", bound)
            .single { it.name == "GW__drive_metadata" }
        tool.executeWithJson("""{"fileId":"f"}""", bound).errorType shouldBe "AUTH_MISSING"
    }

    // ---------------------------------------------------------------------------------------------------------
    // Gmail drafts
    // ---------------------------------------------------------------------------------------------------------

    "a draft is created with a message the plugin built, and is never sent" {
        val result = call("gmail_draft_create", drafts,
            """{"to":"alice@whoz.com, Bob@Client.COM","cc":"carol@whoz.com","subject":"Point projet","body":"Bonjour,\nvoici le point.\n-- \nArchay"}""", responder = created)
        result.success shouldBe true
        mapper.readTree(result.output).get("draftId").textValue() shouldBe "r-123"
        mapper.readTree(result.output).get("sent").booleanValue() shouldBe false
        // One request: the creation. No profile lookup without connected account domains, no send.
        requests.map { it.method to it.path } shouldBe listOf(GoogleMethod.POST to "/gmail/v1/users/me/drafts")
        val message = decodedDraft()
        val (head, body) = message.split("\r\n\r\n", limit = 2)
        head.split("\r\n") shouldBe listOf(
            "To: alice@whoz.com, Bob@client.com", "Cc: carol@whoz.com", "Subject: Point projet",
            "MIME-Version: 1.0", "Content-Type: text/plain; charset=UTF-8", "Content-Transfer-Encoding: base64",
        )
        String(Base64.getMimeDecoder().decode(body.trim()), Charsets.UTF_8) shouldBe "Bonjour,\r\nvoici le point.\r\n-- \r\nArchay"
        result.metadata[GoogleWriter.AUDIT_CREATED_ID] shouldBe "r-123"
        result.metadata[GoogleWriter.AUDIT_RECIPIENT_DOMAINS] shouldBe "client.com,whoz.com"
    }
    "a subject that is not ASCII is encoded, never written raw into the header" {
        call("gmail_draft_create", drafts, """{"to":"a@whoz.com","subject":"Réunion d'équipe — compte rendu détaillé de la semaine écoulée","body":"x"}""", responder = created).success shouldBe true
        val subject = decodedDraft().substringAfter("Subject: ").substringBefore("\r\nMIME-Version")
        subject.split("\r\n ").forEach { word ->
            word.startsWith("=?UTF-8?B?") shouldBe true
            (word.length <= 75) shouldBe true
        }
        subject.split("\r\n ").joinToString("") { String(Base64.getDecoder().decode(it.removePrefix("=?UTF-8?B?").removeSuffix("?=")), Charsets.UTF_8) } shouldBe
            "Réunion d'équipe — compte rendu détaillé de la semaine écoulée"
    }
    "a header cannot be injected through the subject or an address, and nothing is sent" {
        listOf(
            """{"to":"a@whoz.com","subject":"Hi\r\nBcc: spy@evil.test","body":"x"}""",
            """{"to":"a@whoz.com","subject":"Hi\nBcc: spy@evil.test","body":"x"}""",
            """{"to":"a@whoz.com\r\nBcc: spy@evil.test","subject":"Hi","body":"x"}""",
            """{"to":"Alice <a@whoz.com>","subject":"Hi","body":"x"}""",
            """{"to":"\"a@whoz.com\"@evil.test","subject":"Hi","body":"x"}""",
            """{"to":"a@whoz.com; spy@evil.test","subject":"Hi","body":"x"}""",
            """{"to":"not-an-address","subject":"Hi","body":"x"}""",
            """{"to":" , ","subject":"Hi","body":"x"}""",
        ).forEach { args ->
            call("gmail_draft_create", drafts, args, responder = created).errorType shouldBe "INVALID_INPUT"
        }
        requests.size shouldBe 0
    }
    "a body line that looks like a header stays in the body" {
        call("gmail_draft_create", drafts, """{"to":"a@whoz.com","subject":"Hi","body":"\r\nBcc: spy@evil.test\r\n\r\nhello"}""", responder = created).success shouldBe true
        val head = decodedDraft().substringBefore("\r\n\r\n")
        head shouldNotContain "Bcc"
        head shouldNotContain "spy"
    }
    "bcc, sending, replying and attachments are not arguments of the tool" {
        listOf("bcc", "send", "threadId", "attachments", "html").forEach { key ->
            call("gmail_draft_create", drafts, """{"to":"a@whoz.com","subject":"Hi","body":"x","$key":"x"}""", responder = created).errorType shouldBe "UNSUPPORTED"
        }
        requests.size shouldBe 0
    }
    "more than 50 recipients is refused before anything is sent" {
        val many = (1..51).joinToString(",") { "p$it@whoz.com" }
        call("gmail_draft_create", drafts, """{"to":"$many","subject":"Hi","body":"x"}""", responder = created).errorType shouldBe "LIMIT_EXCEEDED"
        requests.size shouldBe 0
    }
    "with connected account domains, the profile is checked first and a personal account is refused" {
        val personal = call("gmail_draft_create", draftsFor("whoz.com"), """{"to":"a@whoz.com","subject":"Hi","body":"x"}""") {
            if (it.path == "/gmail/v1/users/me/profile") response("""{"emailAddress":"someone@gmail.com"}""") else created(it)
        }
        personal.errorType shouldBe "POLICY_DENIED"
        personal.output shouldContain "not in an allowed domain"
        personal.output shouldNotContain "gmail.com"
        requests.none { it.method == GoogleMethod.POST } shouldBe true
        requests.clear()
        val company = call("gmail_draft_create", draftsFor("whoz.com"), """{"to":"a@client.com","subject":"Hi","body":"x"}""") {
            if (it.path == "/gmail/v1/users/me/profile") response("""{"emailAddress":"Charles.Monot@WHOZ.com"}""") else created(it)
        }
        company.success shouldBe true
        company.metadata[GoogleWriter.AUDIT_ACCOUNT_DOMAIN] shouldBe "whoz.com"
        requests.map { it.method } shouldBe listOf(GoogleMethod.GET, GoogleMethod.POST)
    }
    "a failed profile lookup is not a pass" {
        call("gmail_draft_create", draftsFor("whoz.com"), """{"to":"a@whoz.com","subject":"Hi","body":"x"}""") {
            if (it.path == "/gmail/v1/users/me/profile") GoogleResponse(403, "", "") else created(it)
        }.output shouldBe "Google Workspace request refused: UPSTREAM_ERROR (HTTP 403)"
        call("gmail_draft_create", draftsFor("whoz.com"), """{"to":"a@whoz.com","subject":"Hi","body":"x"}""") {
            if (it.path == "/gmail/v1/users/me/profile") response("""{"emailAddress":"no address"}""") else created(it)
        }.errorType shouldBe "UPSTREAM_ERROR"
        requests.none { it.method == GoogleMethod.POST } shouldBe true
    }
    "a refusal of Google on the creation gives only its status" {
        call("gmail_draft_create", drafts, """{"to":"a@whoz.com","subject":"Hi","body":"x"}""") { GoogleResponse(400, "application/json", "SECRET") }
            .output shouldBe "Google Workspace request refused: UPSTREAM_ERROR (HTTP 400)"
    }

    // ---------------------------------------------------------------------------------------------------------
    // Calendar events
    // ---------------------------------------------------------------------------------------------------------

    "an event is created with imposed guest rights, the invitations sent by Google, and a projected answer" {
        val result = call("calendar_event_create", events(),
            """{"calendarId":"primary","summary":"Point projet","description":"Ordre du jour\n1. avancement","location":"Salle 2","start":"2026-05-04T10:00:00+02:00","end":"2026-05-04T11:00:00+02:00","timeZone":"Europe/Paris","attendees":"Alice@WHOZ.com, bob@whoz.com"}""",
            responder = created)
        result.success shouldBe true
        val post = requests.single()
        post.path shouldBe "/calendar/v3/calendars/primary/events"
        post.query["sendUpdates"] shouldBe "all"
        val body = mapper.readTree(post.jsonBody)
        body.get("guestsCanInviteOthers").booleanValue() shouldBe false
        body.get("guestsCanModify").booleanValue() shouldBe false
        body.get("attendees").map { it.get("email").textValue() } shouldBe listOf("Alice@whoz.com", "bob@whoz.com")
        body.get("start").get("dateTime").textValue() shouldBe "2026-05-04T10:00:00+02:00"
        body.get("start").get("timeZone").textValue() shouldBe "Europe/Paris"
        body.fieldNames().asSequence().toSet() shouldBe setOf("summary", "description", "location", "start", "end", "attendees",
            "guestsCanInviteOthers", "guestsCanModify", "reminders")
        val output = mapper.readTree(result.output)
        output.get("eventId").textValue() shouldBe "evt1"
        output.get("invited").intValue() shouldBe 2
        result.output shouldNotContain "SECRET"
        result.metadata[GoogleWriter.AUDIT_CREATED_ID] shouldBe "evt1"
        result.metadata[GoogleWriter.AUDIT_RECIPIENT_DOMAINS] shouldBe "whoz.com"
    }
    "an attendee outside the allowed domains is refused, and nothing is sent" {
        listOf("bob@client.com", "x@sub.whoz.com", "x@whoz.com.evil.io", "x@evilwhoz.com", "a@whoz.com, b@gmail.com").forEach { attendees ->
            val result = call("calendar_event_create", events(),
                """{"calendarId":"primary","summary":"S","start":"2026-05-04T10:00:00Z","end":"2026-05-04T11:00:00Z","attendees":"$attendees"}""", responder = created)
            result.errorType shouldBe "POLICY_DENIED"
            result.output shouldContain "allowed domains"
            result.output shouldNotContain "client.com"
        }
        requests.size shouldBe 0
    }
    "an event without attendees is created without invitations" {
        call("calendar_event_create", events(), """{"calendarId":"primary","summary":"Focus","start":"2026-05-04","end":"2026-05-05"}""", responder = created).success shouldBe true
        val post = requests.single()
        post.query["sendUpdates"] shouldBe "none"
        mapper.readTree(post.jsonBody).get("start").get("date").textValue() shouldBe "2026-05-04"
    }
    "reading a calendar never grants writing to it" {
        val config = """{"calendar":{"enabled":true,"allowedCalendarIds":["team@group.calendar.google.com"]},
            "calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["whoz.com"]}}"""
        val bound = context(services = readServices + writeServices, scope = "$CALENDAR $EVENTS")
        call("calendar_event_create", config, """{"calendarId":"team@group.calendar.google.com","summary":"S","start":"2026-05-04","end":"2026-05-05"}""", bound, created)
            .errorType shouldBe "POLICY_DENIED"
        // And primary is accepted only where writing to my calendar is allowed.
        call("calendar_event_create", events().replace("\"allowMyCalendar\":true", "\"allowMyCalendar\":false,\"writableCalendarIds\":[\"team@group.calendar.google.com\"]"),
            """{"calendarId":"primary","summary":"S","start":"2026-05-04","end":"2026-05-05"}""", responder = created).errorType shouldBe "INVALID_INPUT"
        requests.size shouldBe 0
    }
    "the event window is bounded and its two ends are of the same kind" {
        listOf(
            "2026-05-04T11:00:00Z" to "2026-05-04T10:00:00Z",
            "2026-05-04T10:00:00Z" to "2026-05-04T10:00:00Z",
            "2026-01-01T00:00:00Z" to "2026-02-01T00:00:00.000000001Z",
            "2026-05-04" to "2026-05-04T10:00:00Z",
            "2026-05-04T10:00:00" to "2026-05-04T11:00:00",
            "tomorrow" to "later",
        ).forEach { (start, end) ->
            call("calendar_event_create", events(), """{"calendarId":"primary","summary":"S","start":"$start","end":"$end"}""", responder = created).errorType shouldBe "INVALID_INPUT"
        }
        call("calendar_event_create", events(), """{"calendarId":"primary","summary":"S","start":"2026-01-01T00:00:00Z","end":"2026-02-01T00:00:00Z"}""", responder = created).success shouldBe true
        call("calendar_event_create", events(), """{"calendarId":"primary","summary":"S","start":"2026-05-04T10:00:00Z","end":"2026-05-04T11:00:00Z","timeZone":"Not/AZone"}""", responder = created).errorType shouldBe "INVALID_INPUT"
    }
    "conference, attachments, visibility and guest rights are not arguments of the tool" {
        listOf("conferenceData", "attachments", "visibility", "guestsCanInviteOthers", "organizer", "sendUpdates", "eventId").forEach { key ->
            call("calendar_event_create", events(), """{"calendarId":"primary","summary":"S","start":"2026-05-04","end":"2026-05-05","$key":"x"}""", responder = created)
                .errorType shouldBe "UNSUPPORTED"
        }
        requests.size shouldBe 0
    }
    "with connected account domains, the owner of the primary calendar is checked before the creation" {
        val config = events(",\"connectedAccountDomains\":[\"whoz.com\"]")
        val args = """{"calendarId":"primary","summary":"S","start":"2026-05-04","end":"2026-05-05"}"""
        call("calendar_event_create", config, args) {
            if (it.method == GoogleMethod.GET) response("""{"summary":"me@gmail.com"}""") else created(it)
        }.errorType shouldBe "POLICY_DENIED"
        requests.single().let { it.path shouldBe "/calendar/v3/calendars/primary/events"; it.query["maxResults"] shouldBe "1" }
        requests.clear()
        call("calendar_event_create", config, args) {
            if (it.method == GoogleMethod.GET) response("""{"summary":"charles.monot@whoz.com"}""") else created(it)
        }.metadata[GoogleWriter.AUDIT_ACCOUNT_DOMAIN] shouldBe "whoz.com"
        requests.map { it.method } shouldBe listOf(GoogleMethod.GET, GoogleMethod.POST)
    }
    "without connected account domains a personal account may create events, still inviting only the allowed domains" {
        call("calendar_event_create", events(), """{"calendarId":"primary","summary":"S","start":"2026-05-04","end":"2026-05-05","attendees":"a@whoz.com"}""", responder = created).success shouldBe true
        requests.map { it.method } shouldBe listOf(GoogleMethod.POST)
    }
    "the tool description names the allowed domains and that nothing can be updated or deleted" {
        val description = provider { error("No network") }.provideTools(mapper.readTree(events()), "GW", context()).single { it.name == "GW__calendar_event_create" }.description
        description shouldContain "whoz.com"
        description shouldContain "No update or delete"
        provider { error("No network") }.provideTools(mapper.readTree(drafts), "GW", context()).single().description shouldContain "NOT sent"
    }

    // ---------------------------------------------------------------------------------------------------------
    // Configuration
    // ---------------------------------------------------------------------------------------------------------

    listOf(
        Triple("""{"calendarWrite":{"enabled":true,"allowMyCalendar":true}}""", "INVALID_CONFIG", "calendarWrite.allowedAttendeeDomains"),
        Triple("""{"calendarWrite":{"enabled":true,"allowedAttendeeDomains":["whoz.com"]}}""", "INVALID_CONFIG", "calendarWrite.writableCalendarIds"),
        Triple("""{"calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["*.whoz.com"]}}""", "INVALID_INPUT", "calendarWrite.allowedAttendeeDomains[0]"),
        Triple("""{"calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["WHOZ.com"]}}""", "INVALID_INPUT", "calendarWrite.allowedAttendeeDomains[0]"),
        Triple("""{"calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["@whoz.com"]}}""", "INVALID_INPUT", "calendarWrite.allowedAttendeeDomains[0]"),
        Triple("""{"calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["localhost"]}}""", "INVALID_INPUT", "calendarWrite.allowedAttendeeDomains[0]"),
        Triple("""{"calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["whoz.com","whoz.com"]}}""", "INVALID_CONFIG", "calendarWrite.allowedAttendeeDomains"),
        Triple("""{"calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["whoz.com"],"writableCalendarIds":["primary"]}}""", "INVALID_INPUT", "calendarWrite.writableCalendarIds[0]"),
        Triple("""{"gmailDrafts":{"enabled":true,"connectedAccountDomains":["https://whoz.com"]}}""", "INVALID_INPUT", "gmailDrafts.connectedAccountDomains[0]"),
        Triple("""{"gmailDrafts":{"enabled":true,"allowSend":true}}""", "INVALID_CONFIG", "gmailDrafts"),
        Triple("""{"calendarWrite":{"enabled":true,"allowUpdates":true}}""", "INVALID_CONFIG", "calendarWrite"),
    ).forEach { (config, code, field) ->
        "invalid write configuration $config is refused as $code at $field" {
            val refused = shouldThrow<GoogleConfigRefused> { provider { error("No network") }.provideTools(mapper.readTree(config), "GW", null) }
            refused.code shouldBe code
            refused.field shouldBe field
        }
    }
    "a valid write configuration is accepted at save time, without network or credential" {
        provider { error("No network") }.provideTools(mapper.readTree("""{"gmailDrafts":{"enabled":true,"connectedAccountDomains":["whoz.com"]},
            "calendarWrite":{"enabled":true,"allowMyCalendar":true,"allowedAttendeeDomains":["whoz.com","whoz.fr"]}}"""), "GW", null)
            .map { it.name }.sorted() shouldBe listOf("GW__calendar_event_create", "GW__gmail_draft_create")
    }
    "the plugin declares every service with the scope its code needs, for the host's startup check" {
        GoogleWorkspaceToolProvider { error("No network") }.requiredServiceScopes() shouldBe mapOf(
            "DRIVE" to setOf(DRIVE), "CALENDAR" to setOf(CALENDAR), "GMAIL" to setOf(GMAIL),
            "GMAIL_DRAFTS" to setOf(COMPOSE), "CALENDAR_WRITE" to setOf(EVENTS),
            "DRIVE_WRITE" to setOf("https://www.googleapis.com/auth/drive.file"),
        )
    }
    "the namespace description no longer says read-only once a write service is on" {
        val p = provider { error("No network") }
        p.describeNamespace(mapper.readTree(drafts), "GW", context())!! shouldContain "never sent"
        p.describeNamespace(mapper.readTree(drafts), "GW", context())!! shouldNotContain "read-only"
        p.describeNamespace(mapper.readTree("""{"drive":{"enabled":true,"allowMyDrive":true}}"""), "GW", context())!! shouldContain "read-only"
    }
})
