package io.whozoss.agentos.usage

import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** HTTP dispatch with the real controller; authorization is covered by [UsageAnalyticsControllerIntegrationSpec]. */
class UsageAnalyticsControllerSpec :
    StringSpec({
        val from = "2026-03-10T00:00:00Z"
        val to = "2026-03-12T23:59:59.999Z"
        val enabled = UsageConfigProperties(enabled = true)

        // The application writes dates as ISO strings (spring.jackson.serialization.write-dates-as-timestamps=false).
        fun mvcOf(controller: UsageAnalyticsController): MockMvc =
            MockMvcBuilders
                .standaloneSetup(controller)
                .setMessageConverters(
                    MappingJackson2HttpMessageConverter(
                        jacksonObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS),
                    ),
                ).build()

        fun report(
            users: UsageLeaderboard? = null,
            namespaces: UsageLeaderboard? = null,
        ): UsageAnalyticsReport {
            val aggregate = UsageAggregate(2L, 30L, 70L, 0L, 0L, 100L, 1.5, 1L)
            val board = UsageLeaderboard(listOf(UsageLeaderboardEntry("alpha", "alpha", aggregate)), 0)
            return UsageAnalyticsReport(
                from = Instant.parse(from),
                to = Instant.parse(to),
                totals = aggregate,
                previousTotals = UsageAggregate.EMPTY,
                activeUsers = 1L,
                timeline = listOf(UsageTimelinePoint(LocalDate.parse("2026-03-10"), aggregate)),
                users = users,
                agents = board,
                models = board,
                namespaces = namespaces,
            )
        }

        fun user(isAdmin: Boolean = false) =
            User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "u", email = "u@example.com", isAdmin = isAdmin)

        "every disabled endpoint answers 503 before reading anything" {
            val analytics = mockk<UsageAnalyticsService>()
            val users = mockk<UserService>()
            val namespaces = mockk<NamespaceService>()
            val mvc = mvcOf(UsageAnalyticsController(analytics, users, namespaces))
            val namespaceId = UUID.randomUUID()

            listOf("/api/usage-analytics/platform", "/api/usage-analytics/namespaces/$namespaceId", "/api/usage-analytics/me").forEach { path ->
                val result =
                    mvc
                        .perform(get(path).param("from", from).param("to", to))
                        .andExpect(status().isServiceUnavailable)
                        .andReturn()
                (result.resolvedException as ResponseStatusException).reason shouldBe "Usage tracking is disabled"
            }
            verify { listOf(analytics, users, namespaces) wasNot Called }
        }

        "me ignores a userId query parameter and filters on the current user" {
            val analytics = mockk<UsageAnalyticsService>()
            val users = mockk<UserService>()
            val namespaces = mockk<NamespaceService>()
            val me = user()
            val filter = slot<UsageAnalyticsFilter>()
            every { users.getCurrentUser() } returns me
            every { namespaces.findIdsVisibleTo(me.id.toString(), Action.READ) } returns emptyList()
            every { analytics.report(capture(filter), any(), any(), any()) } returns report()
            val mvc = mvcOf(UsageAnalyticsController(analytics, users, namespaces, enabled))

            mvc
                .perform(get("/api/usage-analytics/me").param("from", from).param("to", to).param("userId", UUID.randomUUID().toString()))
                .andExpect(status().isOk)

            filter.captured.userId shouldBe me.id
        }

        "me passes the visible namespace ids of a plain user and none for a super-admin" {
            val analytics = mockk<UsageAnalyticsService>()
            val users = mockk<UserService>()
            val namespaces = mockk<NamespaceService>()
            val member = user()
            val namespaceId = UUID.randomUUID()
            every { namespaces.findIdsVisibleTo(member.id.toString(), Action.READ) } returns listOf(namespaceId)
            every { analytics.report(any(), any(), any(), any()) } returns report()
            val mvc = mvcOf(UsageAnalyticsController(analytics, users, namespaces, enabled))

            every { users.getCurrentUser() } returns member
            mvc.perform(get("/api/usage-analytics/me").param("from", from).param("to", to)).andExpect(status().isOk)
            verify(exactly = 1) { analytics.report(any(), any(), any(), setOf(namespaceId)) }

            every { users.getCurrentUser() } returns user(isAdmin = true)
            mvc.perform(get("/api/usage-analytics/me").param("from", from).param("to", to)).andExpect(status().isOk)
            verify(exactly = 1) { analytics.report(any(), any(), any(), null) }
        }

        "platform builds its filter from the query and asks for the users and namespaces leaderboards" {
            val analytics = mockk<UsageAnalyticsService>()
            val filter = slot<UsageAnalyticsFilter>()
            val rankBy = slot<UsageRankBy>()
            val include = slot<Set<UsageAnalyticsDimension>>()
            every { analytics.report(capture(filter), capture(rankBy), capture(include), any()) } returns report()
            val mvc = mvcOf(UsageAnalyticsController(analytics, mockk(), mockk(), enabled))
            val namespaceId = UUID.randomUUID()
            val userId = UUID.randomUUID()

            mvc
                .perform(
                    get("/api/usage-analytics/platform")
                        .param("from", from).param("to", to)
                        .param("agentName", "alpha").param("modelName", "gpt-4")
                        .param("namespaceId", namespaceId.toString()).param("userId", userId.toString())
                        .param("rankBy", "COST"),
                ).andExpect(status().isOk)

            filter.captured shouldBe UsageAnalyticsFilter(Instant.parse(from), Instant.parse(to), namespaceId, userId, "alpha", "gpt-4")
            rankBy.captured shouldBe UsageRankBy.COST
            include.captured shouldBe setOf(UsageAnalyticsDimension.USERS, UsageAnalyticsDimension.NAMESPACES)
        }

        "namespace forces the path namespace into the filter and defaults to ranking by tokens" {
            val analytics = mockk<UsageAnalyticsService>()
            val filter = slot<UsageAnalyticsFilter>()
            val rankBy = slot<UsageRankBy>()
            every { analytics.report(capture(filter), capture(rankBy), any(), any()) } returns report()
            val mvc = mvcOf(UsageAnalyticsController(analytics, mockk(), mockk(), enabled))
            val namespaceId = UUID.randomUUID()

            mvc.perform(get("/api/usage-analytics/namespaces/$namespaceId").param("from", from).param("to", to)).andExpect(status().isOk)

            filter.captured.namespaceId shouldBe namespaceId
            rankBy.captured shouldBe UsageRankBy.TOKENS
        }

        "the JSON has ISO days, the users board on namespace and the namespaces board on me only" {
            val analytics = mockk<UsageAnalyticsService>()
            val users = mockk<UserService>()
            val namespaces = mockk<NamespaceService>()
            val board = UsageLeaderboard(emptyList(), 0)
            val me = user()
            every { users.getCurrentUser() } returns me
            every { namespaces.findIdsVisibleTo(any(), any()) } returns emptyList()
            every { analytics.report(any(), any(), match { it == setOf(UsageAnalyticsDimension.USERS) }, any()) } returns report(users = board)
            every { analytics.report(any(), any(), match { it == setOf(UsageAnalyticsDimension.NAMESPACES) }, any()) } returns report(namespaces = board)
            val mvc = mvcOf(UsageAnalyticsController(analytics, users, namespaces, enabled))

            mvc
                .perform(get("/api/usage-analytics/namespaces/${UUID.randomUUID()}").param("from", from).param("to", to))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.timeline[0].day").value("2026-03-10"))
                .andExpect(jsonPath("$.totals.totalTokens").value(100))
                .andExpect(jsonPath("$.totals.unknownCostCount").value(1))
                .andExpect(jsonPath("$.agents.entries[0].key").value("alpha"))
                .andExpect(jsonPath("$.users.otherCount").value(0))
                .andExpect(jsonPath("$.namespaces").doesNotExist())
            mvc
                .perform(get("/api/usage-analytics/me").param("from", from).param("to", to))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.users").doesNotExist())
                .andExpect(jsonPath("$.namespaces.otherCount").value(0))
        }
    })
