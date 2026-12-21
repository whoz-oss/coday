package io.whozoss.agentos.caseEvent

import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.security.SuperAdminCallerSpec
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.json.JsonMapper
import java.time.Instant
import java.util.UUID

/**
 * MVC-layer test for the `after` cursor of `GET /api/case-events/by-parentId/{caseId}`:
 * parameter binding, the unchanged no-cursor behaviour, and the full list for a stale cursor.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class CaseEventRestControllerMvcIntegrationSpec : SuperAdminCallerSpec() {
    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var namespaceService: NamespaceService

    @Autowired lateinit var caseService: CaseService

    @Autowired lateinit var caseEventService: CaseEventService

    private val base = Instant.parse("2026-01-01T00:00:00Z")

    /** A case holding three events (seconds 0, 1, 2 after [base]) and an id of an event of another case. */
    private inner class Fixture {
        val namespace = namespaceService.create(Namespace(name = "case-event-cursor-${UUID.randomUUID()}"))
        val case = caseService.create(Case(namespaceId = namespace.id, title = "cursor"))
        val otherCase = caseService.create(Case(namespaceId = namespace.id, title = "other"))
        val eventIds = listOf(0L, 1L, 2L).map { store(case.id, it) }
        val otherCaseEventId = store(otherCase.id, 1)

        private fun store(
            caseId: UUID,
            seconds: Long,
        ): UUID =
            caseEventService
                .create(
                    WarnEvent(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        namespaceId = namespace.id,
                        caseId = caseId,
                        timestamp = base.plusSeconds(seconds),
                        message = "event $seconds",
                    ),
                ).id
    }

    private fun idsOf(url: String): List<String> {
        val body =
            mockMvc
                .perform(get(url))
                .andExpect(status().isOk)
                .andReturn()
                .response.contentAsString
        return JsonMapper.builder().build().readTree(body).values().map { it.get("id").asString() }.toList()
    }

    init {
        "without after, returns every event of the case" {
            val f = Fixture()

            idsOf("/api/case-events/by-parentId/${f.case.id}") shouldBe f.eventIds.map { it.toString() }
        }

        "with after in the middle, returns only the events strictly after it" {
            val f = Fixture()

            idsOf("/api/case-events/by-parentId/${f.case.id}?after=${f.eventIds[0]}") shouldBe
                listOf(f.eventIds[1], f.eventIds[2]).map { it.toString() }
        }

        "with after on the last event, returns an empty list" {
            val f = Fixture()

            mockMvc
                .perform(get("/api/case-events/by-parentId/${f.case.id}?after=${f.eventIds.last()}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(0))
        }

        "with an unknown after, returns the full list and not an error" {
            val f = Fixture()

            idsOf("/api/case-events/by-parentId/${f.case.id}?after=${UUID.randomUUID()}") shouldBe
                f.eventIds.map { it.toString() }
        }

        "with the id of an event of another case, returns the full list" {
            val f = Fixture()

            idsOf("/api/case-events/by-parentId/${f.case.id}?after=${f.otherCaseEventId}") shouldBe
                f.eventIds.map { it.toString() }
        }

        "with an unparsable after, answers 400" {
            val f = Fixture()

            mockMvc
                .perform(get("/api/case-events/by-parentId/${f.case.id}?after=not-a-uuid"))
                .andExpect(status().isBadRequest)
        }
    }
}
