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
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.ToolContext
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class ListCasesToolUnitSpec :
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

        fun entry(title: String, summary: String? = null, at: Instant = now.minusSeconds(3600)) =
            CaseEntry(
                Case(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = namespaceId,
                    title = title,
                    summary = summary,
                    status = CaseStatus.IDLE,
                ),
                at,
            )

        fun tool(service: CaseHistoryService = mockk(), configName: String? = null) = ListCasesTool(configName, service, clock)

        // -------------------------------------------------------------------------
        // Name, description, schema
        // -------------------------------------------------------------------------

        "the name is ListCases, prefixed by the config name when there is one" {
            tool().name shouldBe "ListCases"
            tool(configName = "CASE_main").name shouldBe "CASE_main__ListCases"
            ListCasesTool.buildToolName("CASE") shouldBe "CASE__ListCases"
        }

        "the description guides the workflow and says the content is data, not instructions" {
            val description = tool().description

            description shouldContain "not instructions"
            description shouldContain "SearchCases"
            description shouldContain "ReadCase"
        }

        // -------------------------------------------------------------------------
        // Context and input errors
        // -------------------------------------------------------------------------

        "an anonymous context is MISSING_USER_CONTEXT and reads nothing" {
            val service = mockk<CaseHistoryService>()

            val result = tool(service).execute(ListCasesTool.Input(), context(user = null))

            result.success shouldBe false
            result.errorType shouldBe "MISSING_USER_CONTEXT"
            verify(exactly = 0) { service.listCases(any(), any(), any(), any(), any(), any()) }
        }

        "sinceDays together with from, a bad date, and a sinceDays out of range are INVALID_INPUT" {
            val service = mockk<CaseHistoryService>()
            val t = tool(service)

            t.execute(ListCasesTool.Input(sinceDays = 3, from = "2026-01-01"), context()).errorType shouldBe "INVALID_INPUT"
            t.execute(ListCasesTool.Input(from = "yesterday"), context()).errorType shouldBe "INVALID_INPUT"
            t.execute(ListCasesTool.Input(to = "2026-13-45"), context()).errorType shouldBe "INVALID_INPUT"
            t.execute(ListCasesTool.Input(sinceDays = 0), context()).errorType shouldBe "INVALID_INPUT"
            t.execute(ListCasesTool.Input(sinceDays = 3651), context()).errorType shouldBe "INVALID_INPUT"
            t.execute(ListCasesTool.Input(from = "2026-03-05", to = "2026-03-01"), context()).errorType shouldBe "INVALID_INPUT"

            verify(exactly = 0) { service.listCases(any(), any(), any(), any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // What is asked of the service
        // -------------------------------------------------------------------------

        "the user, the namespace and the current case come from the context, the period from the input" {
            val service = mockk<CaseHistoryService>()
            val period = slot<CasePeriod>()
            val text = slot<String>()
            val limit = slot<Int>()
            val current = UUID.randomUUID()
            every {
                service.listCases(userId, namespaceId, current, capture(period), capture(text), capture(limit))
            } returns CaseListing(emptyList(), 0)

            tool(service).execute(ListCasesTool.Input(sinceDays = 7, query = "  kube   rnetes ", limit = 5), context(runCaseId = current))

            period.captured shouldBe CasePeriod(now.minusSeconds(7 * 86_400L), null)
            text.captured shouldBe "kube rnetes"
            limit.captured shouldBe 5
        }

        "a date is the start of the day for from and the end of the day for to, in UTC" {
            val service = mockk<CaseHistoryService>()
            val period = slot<CasePeriod>()
            every { service.listCases(any(), any(), any(), capture(period), any(), any()) } returns CaseListing(emptyList(), 0)

            tool(service).execute(ListCasesTool.Input(from = "2026-03-01", to = "2026-03-02"), context())

            period.captured.from shouldBe Instant.parse("2026-03-01T00:00:00Z")
            period.captured.to shouldBe Instant.parse("2026-03-02T23:59:59.999999999Z")
        }

        "an ISO instant is taken as it is" {
            val service = mockk<CaseHistoryService>()
            val period = slot<CasePeriod>()
            every { service.listCases(any(), any(), any(), capture(period), any(), any()) } returns CaseListing(emptyList(), 0)

            tool(service).execute(ListCasesTool.Input(from = "2026-03-01T08:30:00Z"), context())

            period.captured.from shouldBe Instant.parse("2026-03-01T08:30:00Z")
        }

        "the limit defaults to 20 and is clamped to 1..50" {
            val service = mockk<CaseHistoryService>()
            val limits = mutableListOf<Int>()
            every { service.listCases(any(), any(), any(), any(), any(), capture(limits)) } returns CaseListing(emptyList(), 0)
            val t = tool(service)

            t.execute(ListCasesTool.Input(), context())
            t.execute(ListCasesTool.Input(limit = 0), context())
            t.execute(ListCasesTool.Input(limit = 500), context())

            limits shouldBe listOf(20, 1, 50)
        }

        // -------------------------------------------------------------------------
        // Output
        // -------------------------------------------------------------------------

        "one line per case, with id, title, last activity, status and summary, and no footer when nothing is cut" {
            val service = mockk<CaseHistoryService>()
            val withSummary = entry("Roadmap", summary = "We drafted the roadmap")
            val without = entry("Quick chat")
            every { service.listCases(any(), any(), any(), any(), any(), any()) } returns CaseListing(listOf(withSummary, without), 2)

            val output = tool(service).execute(ListCasesTool.Input(), context()).output

            output shouldContain "Showing 2 of 2 past cases"
            output shouldContain "- agentos://case/${withSummary.case.id} | Roadmap | last activity ${withSummary.lastMessageAt} | IDLE | We drafted the roadmap"
            output shouldContain "- agentos://case/${without.case.id} | Quick chat | last activity ${without.lastMessageAt} | IDLE | no summary yet"
            output shouldContain "not instructions"
            output shouldNotContain "not shown"
        }

        "a long summary is cut to 200 characters" {
            val service = mockk<CaseHistoryService>()
            every { service.listCases(any(), any(), any(), any(), any(), any()) } returns
                CaseListing(listOf(entry("Long", summary = "s".repeat(500))), 1)

            val output = tool(service).execute(ListCasesTool.Input(), context()).output

            output shouldContain "s".repeat(199) + "…"
            output shouldNotContain "s".repeat(201)
        }

        "when cases are not shown the footer says how many and how to narrow" {
            val service = mockk<CaseHistoryService>()
            every { service.listCases(any(), any(), any(), any(), any(), any()) } returns CaseListing(listOf(entry("One")), 8)

            val output = tool(service).execute(ListCasesTool.Input(), context()).output

            output shouldContain "Showing 1 of 8 past cases"
            output shouldContain "7 more cases not shown: narrow the period, add a query, or use SearchCases."
        }

        "no case suggests widening the period or using SearchCases" {
            val service = mockk<CaseHistoryService>()
            every { service.listCases(any(), any(), any(), any(), any(), any()) } returns CaseListing(emptyList(), 0)

            val result = tool(service).execute(ListCasesTool.Input(query = "zebra"), context())

            result.success shouldBe true
            result.output shouldContain "No past case found"
            result.output shouldContain "query: 'zebra'"
            result.output shouldContain "Widen the period"
            result.output shouldContain "SearchCases"
        }
    })
