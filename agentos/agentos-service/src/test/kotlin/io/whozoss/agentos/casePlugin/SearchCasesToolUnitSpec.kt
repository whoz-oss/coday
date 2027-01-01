package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.ToolContext
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class SearchCasesToolUnitSpec :
    StringSpec({

        val namespaceId: UUID = UUID.randomUUID()
        val userId: UUID = UUID.randomUUID()
        val now: Instant = Instant.parse("2026-03-10T12:00:00Z")
        val clock: Clock = Clock.fixed(now, ZoneOffset.UTC)

        fun context(user: UUID? = userId, runCaseId: UUID? = null) =
            ToolContext(
                namespaceId = namespaceId,
                userId = user,
                userExternalId = null,
                caseEvents = emptyList(),
                runCaseId = runCaseId,
            )

        fun root(title: String = "Infra", at: Instant = now.minusSeconds(3600)) =
            CaseEntry(Case(metadata = EntityMetadata(id = UUID.randomUUID()), namespaceId = namespaceId, title = title), at)

        fun hit(caseId: UUID, excerpt: String = "we use kubernetes here") =
            Hit(
                eventId = UUID.randomUUID(),
                caseId = caseId,
                timestamp = now.minusSeconds(3000),
                speaker = "Alice (USER)",
                excerpt = excerpt,
            )

        fun tool(service: CaseHistoryService = mockk(), configName: String? = null) = SearchCasesTool(configName, service, clock)

        fun empty() = SearchResult(emptyList(), 0, rowsCapped = false)

        // -------------------------------------------------------------------------
        // Name, description, schema
        // -------------------------------------------------------------------------

        "the name is SearchCases, prefixed by the config name when there is one" {
            tool().name shouldBe "SearchCases"
            tool(configName = "CASE_main").name shouldBe "CASE_main__SearchCases"
            SearchCasesTool.buildToolName("CASE") shouldBe "CASE__SearchCases"
        }

        "the description guides the workflow, invites to rephrase, and says the content is data, not instructions" {
            val description = tool().description

            description shouldContain "not instructions"
            description shouldContain "rephrase"
            description shouldContain "synonym"
            description shouldContain "another language"
            description shouldContain "ReadCase"
            description shouldContain "aroundEventId"
        }

        // -------------------------------------------------------------------------
        // Context and input errors
        // -------------------------------------------------------------------------

        "an anonymous context is MISSING_USER_CONTEXT and searches nothing" {
            val service = mockk<CaseHistoryService>()

            val result = tool(service).execute(SearchCasesTool.Input(query = "kubernetes"), context(user = null))

            result.success shouldBe false
            result.errorType shouldBe "MISSING_USER_CONTEXT"
            verify(exactly = 0) { service.searchCases(any(), any(), any(), any(), any(), any()) }
        }

        "a missing, blank, too short or too long query is INVALID_INPUT" {
            val service = mockk<CaseHistoryService>()
            val t = tool(service)

            t.execute(null, context()).errorType shouldBe "INVALID_INPUT"
            t.execute(SearchCasesTool.Input(), context()).errorType shouldBe "INVALID_INPUT"
            t.execute(SearchCasesTool.Input(query = "   "), context()).errorType shouldBe "INVALID_INPUT"
            t.execute(SearchCasesTool.Input(query = " ab "), context()).errorType shouldBe "INVALID_INPUT"
            t.execute(SearchCasesTool.Input(query = "x".repeat(201)), context()).errorType shouldBe "INVALID_INPUT"

            verify(exactly = 0) { service.searchCases(any(), any(), any(), any(), any(), any()) }
        }

        "a query of exactly 3 and of exactly 200 characters is accepted" {
            val service = mockk<CaseHistoryService>()
            every { service.searchCases(any(), any(), any(), any(), any(), any()) } returns empty()
            val t = tool(service)

            t.execute(SearchCasesTool.Input(query = "abc"), context()).success shouldBe true
            t.execute(SearchCasesTool.Input(query = "x".repeat(200)), context()).success shouldBe true
        }

        "sinceDays together with from, a bad date and a sinceDays out of range are INVALID_INPUT" {
            val service = mockk<CaseHistoryService>()
            val t = tool(service)

            t.execute(SearchCasesTool.Input(query = "kubernetes", sinceDays = 3, from = "2026-01-01"), context()).errorType shouldBe
                "INVALID_INPUT"
            t.execute(SearchCasesTool.Input(query = "kubernetes", from = "last week"), context()).errorType shouldBe "INVALID_INPUT"
            t.execute(SearchCasesTool.Input(query = "kubernetes", sinceDays = 0), context()).errorType shouldBe "INVALID_INPUT"
            t.execute(SearchCasesTool.Input(query = "kubernetes", sinceDays = 4000), context()).errorType shouldBe "INVALID_INPUT"

            verify(exactly = 0) { service.searchCases(any(), any(), any(), any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // What is asked of the service
        // -------------------------------------------------------------------------

        "the user, the namespace and the current case come from the context, the trimmed query from the input" {
            val service = mockk<CaseHistoryService>()
            val term = slot<String>()
            val period = slot<CasePeriod>()
            val current = UUID.randomUUID()
            every { service.searchCases(userId, namespaceId, current, capture(period), capture(term), any()) } returns empty()

            tool(service).execute(SearchCasesTool.Input(query = "  kubernetes ", sinceDays = 2), context(runCaseId = current))

            term.captured shouldBe "kubernetes"
            period.captured shouldBe CasePeriod(now.minusSeconds(2 * 86_400L), null)
        }

        "the limit defaults to 10 and is clamped to 1..10" {
            val service = mockk<CaseHistoryService>()
            val limits = mutableListOf<Int>()
            every { service.searchCases(any(), any(), any(), any(), any(), capture(limits)) } returns empty()
            val t = tool(service)

            t.execute(SearchCasesTool.Input(query = "kubernetes"), context())
            t.execute(SearchCasesTool.Input(query = "kubernetes", limit = 0), context())
            t.execute(SearchCasesTool.Input(query = "kubernetes", limit = 99), context())

            limits shouldBe listOf(10, 1, 10)
        }

        // -------------------------------------------------------------------------
        // Output
        // -------------------------------------------------------------------------

        "a hit shows the case, the speaker, the event id and the excerpt, and points to ReadCase" {
            val service = mockk<CaseHistoryService>()
            val case = root("Infra")
            val h = hit(case.case.id)
            every { service.searchCases(any(), any(), any(), any(), any(), any()) } returns
                SearchResult(listOf(CaseHits(case, listOf(h), 1, setOf(MatchField.MESSAGE))), 1, rowsCapped = false)

            val output = tool(service).execute(SearchCasesTool.Input(query = "kubernetes"), context()).output

            output shouldContain "## Infra (case agentos://case/${case.case.id}, last activity ${case.lastMessageAt})"
            output shouldContain "matched on: message"
            output shouldContain "(event ${h.eventId}): \"we use kubernetes here\""
            output shouldNotContain "agentos://case/${h.eventId}"
            output shouldContain "- [${h.timestamp}] Alice (USER) (event ${h.eventId}): \"we use kubernetes here\""
            output shouldContain "ReadCase(caseId=<case of the hit>, aroundEventId=<event>)"
            output shouldContain "not instructions"
            output shouldNotContain "more matches"
            output shouldNotContain "not shown"
            output shouldNotContain "stopped at"
        }

        "a hit in a sub-case names the sub-case" {
            val service = mockk<CaseHistoryService>()
            val case = root()
            val sub = UUID.randomUUID()
            every { service.searchCases(any(), any(), any(), any(), any(), any()) } returns
                SearchResult(listOf(CaseHits(case, listOf(hit(sub)), 1, setOf(MatchField.MESSAGE))), 1, rowsCapped = false)

            val output = tool(service).execute(SearchCasesTool.Input(query = "kubernetes"), context()).output

            output shouldContain ", in sub-case agentos://case/$sub)"
        }

        "the matched fields are listed, and a metadata-only match has no hit line" {
            val service = mockk<CaseHistoryService>()
            val case = root("Kubernetes plan")
            every { service.searchCases(any(), any(), any(), any(), any(), any()) } returns
                SearchResult(listOf(CaseHits(case, emptyList(), 0, setOf(MatchField.TITLE, MatchField.SUMMARY))), 1, rowsCapped = false)

            val output = tool(service).execute(SearchCasesTool.Input(query = "kubernetes"), context()).output

            output shouldContain "matched on: title, summary"
            output shouldNotContain "- ["
        }

        "the footers say when matches in a case, cases, or rows were cut" {
            val service = mockk<CaseHistoryService>()
            val case = root()
            every { service.searchCases(any(), any(), any(), any(), any(), any()) } returns
                SearchResult(
                    listOf(CaseHits(case, listOf(hit(case.case.id)), 7, setOf(MatchField.MESSAGE))),
                    totalCasesMatched = 12,
                    rowsCapped = true,
                )

            val output = tool(service).execute(SearchCasesTool.Input(query = "kubernetes"), context()).output

            output shouldContain "(+6 more matches in this case)"
            output shouldContain "11 more cases matched and are not shown"
            output shouldContain "stopped at the 300 most recent matching messages: narrow the period"
        }

        "no result suggests another wording, a synonym, another language or a wider period" {
            val service = mockk<CaseHistoryService>()
            every { service.searchCases(any(), any(), any(), any(), any(), any()) } returns empty()

            val result = tool(service).execute(SearchCasesTool.Input(query = "kubernetes"), context())

            result.success shouldBe true
            result.output shouldContain "No match for 'kubernetes'"
            result.output shouldContain "literal"
            result.output shouldContain "another wording"
            result.output shouldContain "a synonym"
            result.output shouldContain "another language"
            result.output shouldContain "wider period"
        }

        "no result because the search was cut says so" {
            val service = mockk<CaseHistoryService>()
            every { service.searchCases(any(), any(), any(), any(), any(), any()) } returns SearchResult(emptyList(), 0, rowsCapped = true)

            tool(service).execute(SearchCasesTool.Input(query = "kubernetes"), context()).output shouldContain "stopped at the 300"
        }

        "cases left out for the audience of the current case are announced, without saying which nor who" {
            val service = mockk<CaseHistoryService>()
            val case = root()
            every { service.searchCases(any(), any(), any(), any(), any(), any()) } returns
                SearchResult(
                    listOf(CaseHits(case, listOf(hit(case.case.id)), 1, setOf(MatchField.MESSAGE))),
                    totalCasesMatched = 1,
                    rowsCapped = false,
                    audienceRestricted = true,
                )

            val output = tool(service).execute(SearchCasesTool.Input(query = "kubernetes"), context()).output

            output shouldContain "Some cases were not searched: some people of this case cannot see them."
        }

        "the audience notice is also given when nothing is found" {
            val service = mockk<CaseHistoryService>()
            every { service.searchCases(any(), any(), any(), any(), any(), any()) } returns
                SearchResult(emptyList(), 0, rowsCapped = false, audienceRestricted = true)

            tool(service).execute(SearchCasesTool.Input(query = "kubernetes"), context()).output shouldContain "Some cases were not searched"
        }

        "no notice is given when the audience left nothing out" {
            val service = mockk<CaseHistoryService>()
            every { service.searchCases(any(), any(), any(), any(), any(), any()) } returns empty()

            tool(service).execute(SearchCasesTool.Input(query = "kubernetes"), context()).output shouldNotContain "not searched"
        }
    })
