package io.whozoss.agentos.usage

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class UsageAnalyticsServiceSpec :
    StringSpec({
        val from = Instant.parse("2026-03-10T00:00:00Z")
        val to = Instant.parse("2026-03-12T23:59:59.999Z")
        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()

        fun record(
            timestamp: Instant,
            userId: UUID? = null,
            agentName: String = "alpha",
            model: String? = "gpt-4",
            tokens: Long = 100L,
            cost: Double? = 1.0,
            namespace: UUID = namespaceId,
        ) = UsageRecord(
            namespaceId = namespace,
            caseId = caseId,
            userId = userId,
            source = UsageSource.LLM,
            outcome = UsageOutcome.COMPLETED,
            agentName = agentName,
            apiModelName = model,
            inputTokens = tokens / 2,
            outputTokens = tokens - tokens / 2,
            totalTokens = tokens,
            cost = cost,
            timestamp = timestamp,
        )

        class Fixture {
            val repository = InMemoryUsageRecordRepository()
            val users = mockk<UserService>()
            val namespaces = mockk<NamespaceService>()
            val service = UsageAnalyticsService(UsageRecordServiceImpl(repository), users, namespaces)

            init {
                every { users.findByIds(any(), any()) } returns emptyList()
                every { namespaces.findByIds(any(), any()) } returns emptyList()
            }

            fun report(
                filter: UsageAnalyticsFilter = UsageAnalyticsFilter(from, to),
                rankBy: UsageRankBy = UsageRankBy.TOKENS,
                include: Set<UsageAnalyticsDimension> = emptySet(),
                visible: Set<UUID>? = null,
            ) = service.report(filter, rankBy, include, visible)
        }

        fun user(
            id: UUID,
            first: String?,
            last: String?,
        ) = User(metadata = EntityMetadata(id = id), externalId = "ext-$id", email = "$id@example.com", firstname = first, lastname = last)

        "totals add up the window and previousTotals only the window of the same length just before" {
            val f = Fixture()
            f.repository.save(record(Instant.parse("2026-03-10T08:00:00Z"), tokens = 100L, cost = 1.0))
            f.repository.save(record(Instant.parse("2026-03-12T08:00:00Z"), tokens = 50L, cost = null))
            // previous window: 2026-03-07T00:00:00Z .. 2026-03-09T23:59:59.999Z (same length, ends 1 ms before `from`)
            f.repository.save(record(Instant.parse("2026-03-08T08:00:00Z"), tokens = 30L, cost = 0.5))
            // before the previous window
            f.repository.save(record(Instant.parse("2026-03-01T08:00:00Z"), tokens = 9999L, cost = 99.0))

            val report = f.report()

            report.totals.totalTokens shouldBe 150L
            report.totals.recordCount shouldBe 2L
            report.totals.cost shouldBe (1.0 plusOrMinus 1e-9)
            report.totals.unknownCostCount shouldBe 1L
            report.previousTotals.totalTokens shouldBe 30L
            report.previousTotals.cost shouldBe (0.5 plusOrMinus 1e-9)
        }

        "the previous period ends one millisecond before the window and has the same length" {
            val previous = previousPeriod(UsageAnalyticsFilter(from, to, agentName = "alpha"))

            previous.to shouldBe from.minusMillis(1)
            java.time.Duration.between(previous.from, previous.to) shouldBe java.time.Duration.between(from, to)
            previous.agentName shouldBe "alpha"
        }

        "the timeline has one point per UTC day, empty days included" {
            val f = Fixture()
            f.repository.save(record(Instant.parse("2026-03-10T08:00:00Z"), tokens = 100L))
            f.repository.save(record(Instant.parse("2026-03-12T08:00:00Z"), tokens = 50L))

            val timeline = f.report().timeline

            timeline.map { it.day } shouldBe listOf(LocalDate.parse("2026-03-10"), LocalDate.parse("2026-03-11"), LocalDate.parse("2026-03-12"))
            timeline.map { it.aggregate.totalTokens } shouldBe listOf(100L, 0L, 50L)
            timeline[1].aggregate shouldBe UsageAggregate.EMPTY
        }

        "agents and models are ranked by tokens, ties broken by key" {
            val f = Fixture()
            val ts = Instant.parse("2026-03-10T08:00:00Z")
            f.repository.save(record(ts, agentName = "zulu", model = "m1", tokens = 100L))
            f.repository.save(record(ts, agentName = "alpha", model = "m2", tokens = 100L))
            f.repository.save(record(ts, agentName = "big", model = null, tokens = 500L))

            val report = f.report()

            report.agents.entries.map { it.key } shouldBe listOf("big", "alpha", "zulu")
            report.models.entries.map { it.key } shouldBe listOf("unknown", "m1", "m2")
            report.agents.entries.first().label shouldBe "big"
        }

        "ranking by cost orders on the known cost" {
            val f = Fixture()
            val ts = Instant.parse("2026-03-10T08:00:00Z")
            f.repository.save(record(ts, agentName = "cheap", tokens = 1000L, cost = 0.1))
            f.repository.save(record(ts, agentName = "pricey", tokens = 10L, cost = 5.0))

            f.report(rankBy = UsageRankBy.COST).agents.entries.map { it.key } shouldBe listOf("pricey", "cheap")
            f.report(rankBy = UsageRankBy.TOKENS).agents.entries.map { it.key } shouldBe listOf("cheap", "pricey")
        }

        "a leaderboard keeps the top 10 and counts the keys left out" {
            val f = Fixture()
            val ts = Instant.parse("2026-03-10T08:00:00Z")
            (1..13).forEach { f.repository.save(record(ts, agentName = "agent-%02d".format(it), tokens = it.toLong())) }

            val agents = f.report().agents

            agents.entries shouldHaveSize 10
            agents.otherCount shouldBe 3
            agents.entries.first().key shouldBe "agent-13"
        }

        "user labels come from the display name, a missing user is Unknown user and no user is No user" {
            val f = Fixture()
            val ts = Instant.parse("2026-03-10T08:00:00Z")
            val ada = UUID.randomUUID()
            val ghost = UUID.randomUUID()
            f.repository.save(record(ts, userId = ada, tokens = 300L))
            f.repository.save(record(ts, userId = ghost, tokens = 200L))
            f.repository.save(record(ts, userId = null, tokens = 100L))
            every { f.users.findByIds(any(), any()) } returns listOf(user(ada, "Ada", "Lovelace"))

            val users = f.report(include = setOf(UsageAnalyticsDimension.USERS)).users!!

            users.entries.map { it.key to it.label } shouldBe
                listOf(ada.toString() to "Ada Lovelace", ghost.toString() to "Unknown user", "none" to "No user")
        }

        "activeUsers counts distinct users even when the users leaderboard is not included" {
            val f = Fixture()
            val ts = Instant.parse("2026-03-10T08:00:00Z")
            val a = UUID.randomUUID()
            val b = UUID.randomUUID()
            f.repository.save(record(ts, userId = a))
            f.repository.save(record(ts.plusSeconds(60), userId = a, agentName = "other"))
            f.repository.save(record(ts, userId = b))
            f.repository.save(record(ts, userId = null))

            val report = f.report()

            report.activeUsers shouldBe 2L
            report.users shouldBe null
            verify(exactly = 0) { f.users.findByIds(any(), any()) }
        }

        "a namespace outside the visible set is labelled Other namespace and its name is never read" {
            val f = Fixture()
            val ts = Instant.parse("2026-03-10T08:00:00Z")
            val hidden = UUID.randomUUID()
            f.repository.save(record(ts, tokens = 200L))
            f.repository.save(record(ts, tokens = 100L, namespace = hidden))
            every { f.namespaces.findByIds(any(), any()) } returns listOf(Namespace(metadata = EntityMetadata(id = namespaceId), name = "Acme"))

            val namespaces = f.report(include = setOf(UsageAnalyticsDimension.NAMESPACES), visible = setOf(namespaceId)).namespaces!!

            namespaces.entries.map { it.key to it.label } shouldBe listOf(namespaceId.toString() to "Acme", hidden.toString() to "Other namespace")
            verify { f.namespaces.findByIds(listOf(namespaceId), any()) }
        }

        "without a visible set every namespace name is shown" {
            val f = Fixture()
            val ts = Instant.parse("2026-03-10T08:00:00Z")
            val other = UUID.randomUUID()
            f.repository.save(record(ts, tokens = 200L))
            f.repository.save(record(ts, tokens = 100L, namespace = other))
            every { f.namespaces.findByIds(any(), any()) } returns
                listOf(
                    Namespace(metadata = EntityMetadata(id = namespaceId), name = "Acme"),
                    Namespace(metadata = EntityMetadata(id = other), name = "Beta"),
                )

            val namespaces = f.report(include = setOf(UsageAnalyticsDimension.NAMESPACES)).namespaces!!

            namespaces.entries.map { it.label } shouldBe listOf("Acme", "Beta")
        }

        "the dimension filters narrow the report" {
            val f = Fixture()
            val ts = Instant.parse("2026-03-10T08:00:00Z")
            f.repository.save(record(ts, agentName = "alpha", tokens = 100L))
            f.repository.save(record(ts, agentName = "beta", tokens = 40L))

            f.report(UsageAnalyticsFilter(from, to, agentName = "beta")).totals.totalTokens shouldBe 40L
        }

        "an inverted period is rejected" {
            val f = Fixture()

            shouldThrow<BadRequestException> { f.report(UsageAnalyticsFilter(to, from)) }
        }

        "a period of more than 366 days is rejected and 366 days is accepted" {
            val f = Fixture()
            val start = Instant.parse("2025-01-01T00:00:00Z")

            shouldThrow<BadRequestException> { f.report(UsageAnalyticsFilter(start, start.plusSeconds(367L * 86400))) }
            f.report(UsageAnalyticsFilter(start, start.plusSeconds(366L * 86400))).timeline shouldHaveSize 367
        }
    })
